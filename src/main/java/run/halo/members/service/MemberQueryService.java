package run.halo.members.service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;
import run.halo.members.vo.MemberVo;

import static run.halo.app.extension.index.query.Queries.equal;

/**
 * Server-side member filtering, sorting, and pagination for console views.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberQueryService {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_SIZE = 20;
    // The grouped management view deliberately requests the complete collection.
    // Keep the limit bounded, but do not silently truncate that view at 500 records.
    // 保持 10000 不动：MCP 的六个批量工具（批量审核建议 / 批量分组 / 生成令牌 / 导出 /
    // 高级搜索 / 重复检测）本来就要求扫全量，压低上限等于静默丢数据。真正该做的是把
    // status 与 groupName 下推到索引（已做），这样这些工具取到的集合已经小了一个量级。
    public static final int MAX_SIZE = 10_000;

    private final ReactiveExtensionClient client;

    public Mono<ListResult<MemberVo>> listMembers(MemberQuery query) {
        return listMembers(query, false);
    }

    /**
     * @param allowSensitiveKeyword 仅成员管理角色传 true：允许按 email/qq 子串搜索；
     *                              只读角色关闭该匹配，避免借关键字做邮箱/QQ 存在性探针（HALO-049）。
     */
    public Mono<ListResult<MemberVo>> listMembers(MemberQuery query, boolean allowSensitiveKeyword) {
        MemberQuery normalizedQuery = query.normalized();

        // 状态与分组都有索引（MemberPlugin 注册了 spec.status / spec.groupName），
        // 下推到 ListOptions 后只回传匹配的那部分，不再「全表拉回来再内存 filter」。
        // MCP 那边 6 个工具都按 status/groupName 取集合，之前每次都是全量 listAll。
        // 关键字是模糊匹配、没有索引，仍留在内存里过滤。
        var optionsBuilder = ListOptions.builder();
        if (normalizedQuery.status() != null) {
            optionsBuilder.andQuery(equal("spec.status", normalizedQuery.status()));
        }
        if (normalizedQuery.groupName() != null) {
            optionsBuilder.andQuery(equal("spec.groupName", normalizedQuery.groupName()));
        }

        Flux<Member> filtered = listByOptions(optionsBuilder.build())
            // 先过滤实体、最后再转 VO：MemberVo.from 要解析加入时间、算摘要，
            // 对不匹配的记录做这些纯属白干（关键词搜索时尤其明显）。
            // 索引查询缩小范围后，matchesStatus / matchesGroup 退化成兜底校验：
            // 索引重建或字段为空时仍能保证结果集正确。
            .filter(member -> matchesStatus(member, normalizedQuery.status()))
            .filter(member -> matchesGroup(member, normalizedQuery.groupName()))
            .filter(member -> matchesKeyword(member, normalizedQuery.keyword(), allowSensitiveKeyword));

        // 单订阅一次扫描 + 排序，避免 count 与分页双重全表扫描（HALO-069）；
        // 分页用 long 计算偏移并夹到 [0, total]，避免大页码溢出。
        return filtered.map(MemberVo::from)
            .sort(comparator(normalizedQuery.sort()))
            .collectList()
            .map(sorted -> {
                int safeTotal = sorted.size();
                long offset = (long) (normalizedQuery.page() - 1) * normalizedQuery.size();
                List<MemberVo> items = offset < 0 || offset >= safeTotal
                    ? List.of()
                    : sorted.subList((int) offset,
                        (int) Math.min(safeTotal, offset + normalizedQuery.size()));
                return new ListResult<>(normalizedQuery.page(),
                    normalizedQuery.size(), safeTotal, items);
            });
    }

    /**
     * 按查询条件取成员，索引不可用时回退全表。
     *
     * <p>插件升级会重建索引，重建期间查询可能报错（而不是返回空）。后台列表宁可慢一点，
     * 也不能因为一次索引重建就打不开。
     */
    private Flux<Member> listByOptions(ListOptions options) {
        return client.listAll(Member.class, options, ExtensionUtil.defaultSort())
            .onErrorResume(error -> {
                log.warn("成员索引查询失败，回退全表扫描", error);
                return client.listAll(Member.class, new ListOptions(),
                    ExtensionUtil.defaultSort());
            })
            // 索引流出到一半报错再切全表会重复发射已发出的条目，按资源名去重
            .distinct(member -> member.getMetadata() != null
                ? member.getMetadata().getName() : member);
    }

    /**
     * 按状态/分组流式取成员：条件先下推到索引，再逐条回传。
     *
     * <p>与 {@link #listMembers(MemberQuery)} 的区别是**没有 MAX_SIZE 截断**：
     * 批量导出、重复检测这类工具本来就要求看全量，走分页会因为 size 上限静默丢数据；
     * 而只要前 N 条的工具（例如自动生成认领令牌）可以在流上 {@code take(n)} 提前结束，
     * 不必先把整张表读进内存。
     */
    public Flux<Member> streamMembers(String status, String groupName) {
        String normalizedStatus = StringUtils.trimToNull(status);
        String normalizedGroup = StringUtils.trimToNull(groupName);
        var optionsBuilder = ListOptions.builder();
        if (normalizedStatus != null) {
            optionsBuilder.andQuery(equal("spec.status", normalizedStatus));
        }
        if (normalizedGroup != null) {
            optionsBuilder.andQuery(equal("spec.groupName", normalizedGroup));
        }
        return listByOptions(optionsBuilder.build())
            .filter(member -> matchesStatus(member, normalizedStatus))
            .filter(member -> matchesGroup(member, normalizedGroup));
    }

    /**
     * 只统计数量时走 {@code countBy}，不把实体拉进内存。
     *
     * <p>索引重建期间 countBy 也可能失败，此时回退到按条件计数，保证工具不因一次重建报错。
     */
    public Mono<Long> countMembers(String status, String groupName) {
        String normalizedStatus = StringUtils.trimToNull(status);
        String normalizedGroup = StringUtils.trimToNull(groupName);
        if (normalizedStatus == null && normalizedGroup == null) {
            // countBy 需要至少一个可下推条件，无条件时退回流式计数
            return streamMembers(null, null).count();
        }
        var optionsBuilder = ListOptions.builder();
        if (normalizedStatus != null) {
            optionsBuilder.andQuery(equal("spec.status", normalizedStatus));
        }
        if (normalizedGroup != null) {
            optionsBuilder.andQuery(equal("spec.groupName", normalizedGroup));
        }
        return client.countBy(Member.class, optionsBuilder.build())
            .onErrorResume(error -> {
                log.warn("成员索引计数失败，回退流式计数", error);
                return streamMembers(normalizedStatus, normalizedGroup).count();
            });
    }

    private boolean matchesStatus(Member member, String status) {
        return StringUtils.isBlank(status)
            || status.equals(member.getSpec() == null ? null : member.getSpec().getStatus());
    }

    private boolean matchesGroup(Member member, String groupName) {
        return StringUtils.isBlank(groupName)
            || groupName.equals(member.getSpec() == null
                ? null : member.getSpec().getGroupName());
    }

    private boolean matchesKeyword(Member member, String keyword, boolean allowSensitiveKeyword) {
        if (StringUtils.isBlank(keyword) || member.getSpec() == null) {
            return true;
        }

        String searchTerm = keyword.toLowerCase();
        var spec = member.getSpec();
        boolean baseMatch = contains(spec.getDisplayName(), searchTerm)
            || contains(spec.getSchool(), searchTerm);
        if (allowSensitiveKeyword) {
            return baseMatch || contains(spec.getEmail(), searchTerm)
                || contains(spec.getQq(), searchTerm);
        }
        return baseMatch;
    }

    private boolean contains(String value, String searchTerm) {
        return value != null && value.toLowerCase().contains(searchTerm);
    }

    private Comparator<MemberVo> comparator(String sort) {
        // 次级键用资源名保证全序：排序值相同（同一秒创建、同名）时跨页不会重复或遗漏
        Comparator<MemberVo> tieBreaker = Comparator.comparing(
            (MemberVo member) -> member.getMetadata() == null ? ""
                : StringUtils.defaultString(member.getMetadata().getName()),
            String.CASE_INSENSITIVE_ORDER);
        return switch (sort) {
            case "createdTime-asc" -> Comparator.comparing(this::createdAt).thenComparing(tieBreaker);
            case "name-asc" -> Comparator.comparing(this::displayName,
                String.CASE_INSENSITIVE_ORDER).thenComparing(tieBreaker);
            case "name-desc" -> Comparator.comparing(this::displayName,
                String.CASE_INSENSITIVE_ORDER).reversed().thenComparing(tieBreaker);
            case "createdTime-desc" -> Comparator.comparing(this::createdAt)
                .reversed().thenComparing(tieBreaker);
            case "sortOrder-asc" -> manualOrder();
            default -> Comparator.comparing(this::createdAt)
                .reversed().thenComparing(tieBreaker);
        };
    }

    /**
     * 「手动顺序」＝后台成员管理页长按卡片拖出来的那套序号，与前台成员卡用的是同一个比较规则：
     * 排过序的按序号在前，没排过的按「加入时间 → 名称 → 资源名」依次排在后面。
     * 两边规则必须一致，否则后台看到的顺序和前台不是一回事。
     */
    private Comparator<MemberVo> manualOrder() {
        Comparator<MemberVo> bySortOrder = Comparator.comparing(
            (MemberVo member) -> member.getSpec() == null ? null : member.getSpec().getSortOrder(),
            Comparator.nullsLast(Comparator.naturalOrder()));
        return bySortOrder
            .thenComparing((MemberVo member) -> member.getJoinedAtTs(),
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(this::displayName, String.CASE_INSENSITIVE_ORDER)
            .thenComparing((MemberVo member) -> member.getMetadata() == null ? ""
                : StringUtils.defaultString(member.getMetadata().getName()),
                String.CASE_INSENSITIVE_ORDER);
    }

    private Instant createdAt(MemberVo member) {
        Instant creationTimestamp = member.getMetadata() == null
            ? null : member.getMetadata().getCreationTimestamp();
        return creationTimestamp == null ? Instant.EPOCH : creationTimestamp;
    }

    private String displayName(MemberVo member) {
        return member.getSpec() == null
            ? "" : StringUtils.defaultString(member.getSpec().getDisplayName());
    }


    public record MemberQuery(
        int page,
        int size,
        String keyword,
        String status,
        String groupName,
        String sort
    ) {
        public MemberQuery normalized() {
            int normalizedPage = page < 1 ? DEFAULT_PAGE : page;
            int normalizedSize = size < 1 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
            return new MemberQuery(
                normalizedPage,
                normalizedSize,
                StringUtils.trimToNull(keyword),
                StringUtils.trimToNull(status),
                StringUtils.trimToNull(groupName),
                StringUtils.defaultIfBlank(sort, "createdTime-desc")
            );
        }
    }
}
