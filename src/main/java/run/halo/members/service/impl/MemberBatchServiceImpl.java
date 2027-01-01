package run.halo.members.service.impl;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;
import run.halo.members.MemberGroup;
import run.halo.members.exception.PayloadTooLargeException;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.service.MemberBatchService;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;

/**
 * 成员批量操作服务实现
 *
 * <p>批量审核 / 删除 / 改分组以「资源名」为单位，结果可以直接按名字求差集；
 * 批量导入以「一行数据」为单位，成功与否只能按行判定。两者的失败清单不在同一个
 * 名字域，因此分别用 {@link #toBatchResult} 与 {@link #toImportResult} 汇总。
 *
 * @author Sky
 * @since 2.1.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberBatchServiceImpl implements MemberBatchService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int BATCH_CONCURRENCY = 8;

    /** 批量审核/删除/改分组单次最多处理的资源名条数。 */
    public static final int MAX_BATCH_ITEMS = 500;
    /** 导出单次最多导出的成员条数。 */
    public static final int MAX_EXPORT_ITEMS = 5_000;
    /** 导出内容字符上限（CSV/JSON），超过返回 413 而不是无限拼接。 */
    public static final int MAX_EXPORT_CHARS = 8_000_000;
    /** 单次导入最多接受的行数。 */
    public static final int MAX_IMPORT_ROWS = 2_000;
    /** 导入请求体字符上限（CSV/JSON）。 */
    public static final int MAX_IMPORT_CHARS = 4_000_000;

    /** 资源名白名单：{@code metadata.name} 同时是 URL 路径片段，只能是这个字符集。 */
    private static final String NAME_ILLEGAL_CHARS = "[^a-z0-9-]";
    private static final int NAME_MAX_LENGTH = 63;

    private final ReactiveExtensionClient client;
    private final MemberFinderImpl memberFinder;
    /** 导入串行闸门：判重与创建之间没有唯一索引，并发导入会各自通过判重造成重复成员（HALO-067）。 */
    private final java.util.concurrent.atomic.AtomicBoolean importInProgress =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    private Mono<BatchOperationResult> withImportGate(
        java.util.function.Supplier<Mono<BatchOperationResult>> action) {
        return Mono.defer(() -> {
            if (!importInProgress.compareAndSet(false, true)) {
                return Mono.just(BatchOperationResult.failed(0, "已有导入任务正在进行，请稍后重试"));
            }
            try {
                return action.get().doFinally(signal -> importInProgress.set(false));
            } catch (RuntimeException error) {
                // 同步抛错时 doFinally 尚未挂上，必须在这里释放闸门，否则后续导入全被拒（HALO-223）
                importInProgress.set(false);
                throw error;
            }
        });
    }

    @Override
    public Mono<BatchOperationResult> batchApprove(List<String> memberNames, boolean approved) {
        log.info("批量审核成员: count={}, approved={}", sizeOf(memberNames), approved);

        return executeBatch(memberNames, "审核成员失败", member -> {
            // 状态守卫：只有待审（PENDING）成员才能被批准/拒绝。
            // 撤回中、已批准、已拒绝等状态保持不变，也不再置待发通知，避免重复发信。
            var spec = member.getSpec();
            if (spec == null || !"PENDING".equals(spec.getStatus())) {
                return Mono.just(false);
            }
            spec.setStatus(approved ? "APPROVED" : "REJECTED");
            MetadataUtil.nullSafeAnnotations(member)
                .put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_PENDING);
            return client.update(member).thenReturn(true);
        });
    }

    @Override
    public Mono<BatchOperationResult> batchDelete(List<String> memberNames) {
        log.info("批量删除成员: count={}", sizeOf(memberNames));

        return executeBatch(memberNames, "删除成员失败", member -> client.delete(member).thenReturn(true));
    }

    @Override
    public Mono<BatchOperationResult> batchChangeGroup(List<String> memberNames, String groupName) {
        var requested = trimToNull(groupName);
        if (requested == null) {
            return Mono.just(BatchOperationResult.failed(sizeOf(memberNames), "分组名称不能为空"));
        }
        if (memberNames == null || memberNames.isEmpty()) {
            return Mono.just(BatchOperationResult.failed(0, "成员列表为空"));
        }
        // 分组必须真实存在：支持传资源名或显示名，最终统一写资源名（与导入解析口径一致）。
        // 分组不存在时直接失败，避免整批成员被写成谁也不认识的「伪分组」落进未分组。
        return client.listAll(MemberGroup.class, new ListOptions(), ExtensionUtil.defaultSort())
            .collectList()
            .flatMap(groups -> {
                String canonical = null;
                var displayMatches = new ArrayList<String>();
                for (MemberGroup group : groups) {
                    String name = group.getMetadata() == null ? null : group.getMetadata().getName();
                    if (name == null) {
                        continue;
                    }
                    String display = group.getSpec() == null ? null
                        : trimToNull(group.getSpec().getDisplayName());
                    if (requested.equals(name)) {
                        canonical = name;
                        break;
                    }
                    if (display != null && requested.equals(display)) {
                        displayMatches.add(name);
                    }
                }
                if (canonical == null && displayMatches.size() > 1) {
                    // 同名显示名不再静默取先到者，要求管理员明确指定资源名（HALO-198）
                    return Mono.just(BatchOperationResult.failed(sizeOf(memberNames),
                        "存在多个显示名相同的分组（" + displayMatches.size()
                            + " 个），请改用分组资源名指定；候选：" + String.join("、", displayMatches)));
                }
                if (displayMatches.size() == 1) {
                    canonical = displayMatches.get(0);
                }
                if (canonical == null) {
                    return Mono.just(BatchOperationResult.failed(sizeOf(memberNames),
                        "分组不存在：" + requested));
                }
                final String target = canonical;
                log.info("批量修改分组: count={}, groupName={}", sizeOf(memberNames), target);

                return executeBatch(memberNames, "修改成员分组失败", member -> {
                    if (member.getSpec() == null) {
                        return Mono.just(false);
                    }
                    member.getSpec().setGroupName(target);
                    return client.update(member).thenReturn(true);
                });
            });
    }

    private Mono<BatchOperationResult> executeBatch(List<String> memberNames, String errorMessage,
        Function<Member, Mono<Boolean>> operation) {
        List<String> normalizedNames = normalizeMemberNames(memberNames);
        if (normalizedNames.isEmpty()) {
            return Mono.just(BatchOperationResult.failed(0, "成员列表为空"));
        }
        if (normalizedNames.size() > MAX_BATCH_ITEMS) {
            return Mono.error(new PayloadTooLargeException(
                "批量操作单次最多 " + MAX_BATCH_ITEMS + " 条，当前 " + normalizedNames.size() + " 条"));
        }

        return Flux.fromIterable(normalizedNames)
            .flatMap(name -> client.fetch(Member.class, name)
                .flatMap(member -> operation.apply(member)
                    .flatMap(applied -> Boolean.TRUE.equals(applied) ? Mono.just(name) : Mono.empty()))
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("成员不存在，跳过: {}", name);
                    return Mono.<String>empty();
                }))
                .onErrorResume(e -> {
                    log.error("{}: name={}", errorMessage, name, e);
                    return Mono.empty();
                }),
                BATCH_CONCURRENCY
            )
            .collectList()
            .map(successList -> toBatchResult(normalizedNames, successList));
    }

    /**
     * 按资源名汇总批量操作结果，入参与出参在同一个名字域（{@code metadata.name}）。
     */
    private BatchOperationResult toBatchResult(List<String> memberNames, List<String> successList) {
        int success = successList.size();
        int total = memberNames.size();

        // 批量操作都会改到前台可见集合（状态/分组/删除），但一次都没成功时集合没变，
        // 这时候清缓存只会白白打掉命中率，等下次真的写入再清。
        if (success > 0) {
            memberFinder.evictCache();
        }

        if (success == total) {
            return BatchOperationResult.success(total);
        }

        Set<String> successfulMembers = Set.copyOf(successList);
        List<String> failed = memberNames.stream()
            .filter(name -> !successfulMembers.contains(name))
            .toList();
        return BatchOperationResult.partial(total, success, failed);
    }

    private List<String> normalizeMemberNames(List<String> memberNames) {
        if (memberNames == null || memberNames.isEmpty()) {
            return List.of();
        }
        return memberNames.stream()
            .filter(name -> name != null && !name.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new))
            .stream()
            .toList();
    }

    private int sizeOf(List<String> memberNames) {
        return memberNames == null ? 0 : memberNames.size();
    }

    private static void requireImportSize(String data) {
        if (data != null && data.length() > MAX_IMPORT_CHARS) {
            throw new PayloadTooLargeException(
                "导入数据超过 " + MAX_IMPORT_CHARS + " 字符上限，请拆分后重试");
        }
    }

    @Override
    public Mono<String> exportToCSV(List<String> memberNames) {
        return exportToCSVChunks(memberNames)
            .collect(Collectors.joining());
    }

    /**
     * 流式导出 CSV：逐条查询、逐条输出，内存占用只与单条记录相关，不随导出总量线性增长。
     */
    @Override
    public Flux<String> exportToCSVChunks(List<String> memberNames) {
        List<String> names = normalizeMemberNames(memberNames);
        log.info("导出成员数据为CSV: count={}", names.size());
        if (names.isEmpty()) {
            // 空选不再导出整表：只回表头，避免误操作把全部成员资料导出
            return Flux.just("\ufeff" + CSV_HEADER + "\n");
        }
        if (names.size() > MAX_EXPORT_ITEMS) {
            return Flux.error(new PayloadTooLargeException(
                "单次最多导出 " + MAX_EXPORT_ITEMS + " 名成员，当前 " + names.size() + " 名"));
        }
        DateTimeFormatter formatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        // 单遍预取 + 预检：先确认全部成员存在且总字符数未超限，再开始发射响应体，
        // 消除「响应头已提交后超限抛错导致 200 截断文件」与「双查竞态静默少行」（HALO-065/219）。
        return fetchAllForExport(names)
            .map(members -> {
                var csv = new StringBuilder("\ufeff" + CSV_HEADER + "\n");
                for (Member member : members) {
                    if (member.getSpec() != null) {
                        appendCsvRow(csv, member, formatter);
                    }
                }
                if (csv.length() > MAX_EXPORT_CHARS) {
                    throw new PayloadTooLargeException(
                        "导出内容超过 " + MAX_EXPORT_CHARS + " 字符上限，请缩小导出范围");
                }
                return csv.toString();
            })
            .flatMapMany(content -> Flux.defer(() -> chunkString(content, 32_768)));
    }

    /** 把已预检的内容按固定大小切片发射，避免构造超长单条响应帧。 */
    private static Flux<String> chunkString(String content, int size) {
        if (content.isEmpty()) {
            return Flux.empty();
        }
        return Flux.range(0, (content.length() + size - 1) / size)
            .map(i -> content.substring(i * size, Math.min((i + 1) * size, content.length())));
    }

    /** 单遍按名单读取成员；任一缺失立即报错，绝不在导出中途静默少行。 */
    private Mono<List<Member>> fetchAllForExport(List<String> names) {
        return Flux.fromIterable(names)
            .concatMap(name -> fetchForExport(name)
                .switchIfEmpty(Mono.error(new IllegalArgumentException("成员不存在: " + name))))
            .collectList();
    }

    private static final String CSV_HEADER = "账号名称,邮箱,所属学校,QQ号,分组,状态,QQ加好友链接,创建时间";

    private Mono<Member> fetchForExport(String name) {
        return client.fetch(Member.class, name);
    }

    /**
     * 导出前先核对名单：缺失的成员不再静默跳过，而是整批报错并列出缺失 ID（HALO-068），
     * 避免用户拿到少了几行却毫无提示的导出文件。
     */
    private Mono<Void> requireAllExist(List<String> names) {
        return Flux.fromIterable(names)
            .concatMap(name -> client.fetch(Member.class, name)
                .hasElement()
                .flatMap(exists -> exists ? Mono.<String>empty() : Mono.just(name)))
            .collectList()
            .flatMap(missing -> missing.isEmpty()
                ? Mono.empty()
                : Mono.error(new IllegalArgumentException(
                    "以下成员不存在: " + String.join(", ", missing))));
    }

    private static StringBuilder appendCsvRow(StringBuilder csv, Member member,
        DateTimeFormatter formatter) {
        Member.MemberSpec spec = member.getSpec();
        if (spec == null) {
            return csv;
        }
        csv.append(escapeCsv(spec.getDisplayName())).append(",");
        csv.append(escapeCsv(spec.getEmail())).append(",");
        csv.append(escapeCsv(spec.getSchool())).append(",");
        csv.append(escapeCsv(spec.getQq())).append(",");
        csv.append(escapeCsv(spec.getGroupName())).append(",");
        csv.append(escapeCsv(spec.getStatus())).append(",");
        csv.append(escapeCsv(spec.getQqFriendLink())).append(",");
        Instant creationTime = member.getMetadata() == null
            ? null : member.getMetadata().getCreationTimestamp();
        if (creationTime != null) {
            csv.append(creationTime.atZone(java.time.ZoneId.systemDefault())
                .toLocalDateTime().format(formatter));
        }
        csv.append("\n");
        if (csv.length() > MAX_EXPORT_CHARS) {
            throw new PayloadTooLargeException("导出内容超过 " + MAX_EXPORT_CHARS + " 字符上限，请缩小导出范围");
        }
        return csv;
    }

    @Override
    public Mono<String> exportToJSON(List<String> memberNames) {
        return exportToJSONChunks(memberNames)
            .collect(Collectors.joining());
    }

    /** 流式导出 JSON 数组：逐条序列化输出，不把全文拼进一个字符串。 */
    @Override
    public Flux<String> exportToJSONChunks(List<String> memberNames) {
        List<String> names = normalizeMemberNames(memberNames);
        log.info("导出成员数据为JSON: count={}", names.size());
        if (names.isEmpty()) {
            return Flux.just("[]");
        }
        if (names.size() > MAX_EXPORT_ITEMS) {
            return Flux.error(new PayloadTooLargeException(
                "单次最多导出 " + MAX_EXPORT_ITEMS + " 名成员，当前 " + names.size() + " 名"));
        }
        var writer = MAPPER.writerWithDefaultPrettyPrinter();
        // 与 CSV 同口径：先单遍预取并预检总大小，再发射 "[" / 内容 / "]"，杜绝 200 截断与少行（HALO-219）
        return fetchAllForExport(names)
            .map(members -> {
                var sb = new StringBuilder("[");
                boolean first = true;
                for (Member member : members) {
                    try {
                        if (!first) {
                            sb.append(',');
                        }
                        sb.append(writer.writeValueAsString(member));
                        first = false;
                        if (sb.length() > MAX_EXPORT_CHARS) {
                            throw new PayloadTooLargeException(
                                "导出内容超过 " + MAX_EXPORT_CHARS + " 字符上限，请缩小导出范围");
                        }
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                        throw new RuntimeException("导出JSON失败: " + e.getMessage(), e);
                    }
                }
                sb.append(']');
                return sb.toString();
            })
            .flatMapMany(content -> Flux.defer(() -> chunkString(content, 32_768)));
    }

    @Override
    public Mono<BatchOperationResult> batchImportFromJSON(String jsonData, String defaultGroup) {
        log.info("从JSON批量导入成员: defaultGroup={}", defaultGroup);

        return withImportGate(() -> Mono.fromCallable(() -> {
            requireImportSize(jsonData);
            var rootNode = MAPPER.readTree(jsonData);
            if (!rootNode.isArray()) {
                throw new IllegalArgumentException("JSON数据必须是数组格式");
            }
            if (rootNode.size() > MAX_IMPORT_ROWS) {
                throw new PayloadTooLargeException(
                    "单次最多导入 " + MAX_IMPORT_ROWS + " 行，当前 " + rootNode.size() + " 行");
            }

            List<ImportRow> rows = new ArrayList<>();
            int index = 0;
            for (var node : rootNode) {
                index++;
                Member.MemberSpec spec = new Member.MemberSpec();
                spec.setDisplayName(jsonText(node, "displayName"));
                spec.setEmail(jsonText(node, "email"));
                spec.setSchool(jsonText(node, "school"));
                spec.setQq(jsonText(node, "qq"));
                if (node.has("groupName")) {
                    String groupName = jsonText(node, "groupName");
                    if (groupName != null && !groupName.isBlank()) {
                        spec.setGroupName(groupName.trim());
                    } else if (defaultGroup != null && !defaultGroup.isBlank()) {
                        spec.setGroupName(defaultGroup);
                    }
                } else if (defaultGroup != null && !defaultGroup.isBlank()) {
                    spec.setGroupName(defaultGroup);
                }
                spec.setQqFriendLink(jsonText(node, "qqFriendLink"));
                spec.setAvatar(jsonText(node, "avatar"));
                spec.setBackground(jsonText(node, "background"));
                spec.setStatus("PENDING");
                rows.add(new ImportRow(rowLabel(spec, index), spec));
            }
            return rows;
        })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(rows -> resolveGroupNames(rows)
                .flatMap(resolved -> importRows(resolved, "JSON数据为空"))));
    }

    @Override
    public Mono<BatchOperationResult> batchImportFromCSV(String csvData, String defaultGroup) {
        log.info("从CSV批量导入成员: defaultGroup={}", defaultGroup);

        return withImportGate(() -> Mono.fromCallable(() -> {
            requireImportSize(csvData);
            // 按 RFC 4180 记录解析：引号内的换行属于同一字段，不能先按行切分（否则多行字段被拆坏）
            List<List<String>> records = parseCsvRecords(sanitizeCsvText(csvData));
            if (records.size() < 2) {
                throw new IllegalArgumentException("CSV数据必须包含头部和至少一行数据");
            }

            List<String> headers = new ArrayList<>(records.get(0).size());
            for (String rawHeader : records.get(0)) {
                headers.add(stripBom(rawHeader).trim());
            }

            List<ImportRow> rows = new ArrayList<>();
            for (int i = 1; i < records.size(); i++) {
                List<String> record = records.get(i);
                if (record.size() == 1 && record.get(0).trim().isEmpty()) {
                    continue;
                }

                Member.MemberSpec spec = new Member.MemberSpec();
                for (int j = 0; j < headers.size(); j++) {
                    // 列数不足按空值补齐。旧实现直接 continue 丢掉整行：
                    // 导 100 行只入库 90 行却报"全部成功"，用户无从发现。
                    // 不对字段做 trim，保留引号内前后空格，保证导出→导入逐字往返（HALO-066）
                    String value = j < record.size() ? stripBom(record.get(j)) : "";
                    // 还原导出时为防 Excel 公式注入加的前导单引号（HALO-066）
                    if (value.length() > 1 && value.charAt(0) == '\''
                        && "=+-@\t\r".indexOf(value.charAt(1)) >= 0) {
                        value = value.substring(1);
                    }
                    // 空单元格不写字段：写进去是空字符串，而「未填分组」的判定用的是
                    // groupName == null，空串会绕过默认分组变成「空名字分组」。
                    if (value.isEmpty()) {
                        continue;
                    }
                    switch (headers.get(j)) {
                        case "displayName", "账号名称" -> spec.setDisplayName(value);
                        case "email", "邮箱" -> spec.setEmail(value);
                        case "school", "所属学校" -> spec.setSchool(value);
                        case "qq", "QQ号" -> spec.setQq(value);
                        case "groupName", "分组" -> spec.setGroupName(value.trim());
                        case "qqFriendLink", "QQ加好友链接" -> spec.setQqFriendLink(value);
                        default -> {
                            // 未知列忽略：导出文件多了新列不该让整批失败
                        }
                    }
                }

                if (spec.getGroupName() == null && defaultGroup != null && !defaultGroup.isBlank()) {
                    spec.setGroupName(defaultGroup);
                }
                spec.setStatus("PENDING");
                rows.add(new ImportRow(rowLabel(spec, i), spec));
                if (rows.size() > MAX_IMPORT_ROWS) {
                    throw new PayloadTooLargeException(
                        "单次最多导入 " + MAX_IMPORT_ROWS + " 行");
                }
            }
            return rows;
        })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(rows -> resolveGroupNames(rows)
                .flatMap(resolved -> importRows(resolved, "CSV数据为空"))));
    }

    /**
     * 把导入行里的分组值解析成真实的分组资源名。
     *
     * <p>入库的 {@code spec.groupName} 必须等于 {@code MemberGroup.metadata.name}，
     * 否则前台按分组聚合时这一行谁也不认识，直接落进「未分组」。
     * 而 CSV 模板和手工编辑里，人写的往往是分组的<b>显示名</b>（「校友」而不是
     * {@code alumni}）——旧实现不做任何解析，照着模板导入就是全员未分组，
     * 且不会报错，站长只能在前台发现分组是空的。
     *
     * <p>这里两种写法都认：命中资源名原样保留，命中显示名换成资源名；
     * 两种都不是时保留原值（旧数据里可能真有手写的分组名，静默改掉更糟），只记一条日志。
     */
    private Mono<List<ImportRow>> resolveGroupNames(List<ImportRow> rows) {
        boolean hasGroup = rows.stream()
            .anyMatch(row -> trimToNull(row.spec().getGroupName()) != null);
        if (!hasGroup) {
            return Mono.just(rows);
        }

        return client.listAll(MemberGroup.class, new ListOptions(), ExtensionUtil.defaultSort())
            .collectList()
            .map(groups -> {
                Map<String, String> aliasToName = new HashMap<>();
                Set<String> ambiguousAliases = new java.util.HashSet<>();
                for (MemberGroup group : groups) {
                    String name = group.getMetadata() == null ? null : group.getMetadata().getName();
                    if (name == null) {
                        continue;
                    }
                    aliasToName.put(name, name);
                    String displayName = group.getSpec() == null
                        ? null : trimToNull(group.getSpec().getDisplayName());
                    if (displayName != null) {
                        if (aliasToName.putIfAbsent(displayName, name) != null
                            && !displayName.equals(name)) {
                            // 同名显示名不再静默取先到者（HALO-198）
                            ambiguousAliases.add(displayName);
                        }
                    }
                }
                for (ImportRow row : rows) {
                    String raw = trimToNull(row.spec().getGroupName());
                    if (raw == null) {
                        continue;
                    }
                    if (ambiguousAliases.contains(raw)) {
                        throw new IllegalArgumentException("分组显示名「" + raw
                            + "」对应多个分组，请改用分组资源名后重新导入");
                    }
                    String resolved = aliasToName.get(raw);
                    if (resolved == null) {
                        log.warn("导入的分组不存在，保留原值: group={}, row={}", raw, row.label());
                        continue;
                    }
                    row.spec().setGroupName(resolved);
                }
                return rows;
            });
    }

    /**
     * 导入主流程：行级预校验 -> 判重 -> 并发创建 -> 按行汇总。
     *
     * <p>失败粒度是「行」而不是「批」。旧实现里，单行数据有问题（字段全空触发 NPE）
     * 会在 {@code flatMap} 的 mapper 中同步抛出，异常越过了内层的 {@code onErrorResume}
     * 直接冒到最外层，于是整批归零，只回一句「解析CSV失败: null」。
     */
    private Mono<BatchOperationResult> importRows(List<ImportRow> rows, String emptyMessage) {
        if (rows.isEmpty()) {
            return Mono.just(BatchOperationResult.failed(0, emptyMessage));
        }

        List<ImportOutcome> rejected = new ArrayList<>();
        List<ImportRow> candidates = new ArrayList<>();
        for (ImportRow row : rows) {
            String problem = validateRow(row.spec());
            if (problem != null) {
                rejected.add(ImportOutcome.failed(row.label(), problem));
            } else {
                candidates.add(row);
            }
        }

        return existingMemberIndex()
            .flatMap(index -> {
                List<ImportRow> toCreate = new ArrayList<>();
                int skipped = 0;
                for (ImportRow row : candidates) {
                    String qqKey = qqKey(row.spec());
                    String emailKey = emailKey(row.spec());
                    if (qqKey == null && emailKey == null) {
                        // 既无 QQ 也无邮箱，没有可靠的判重依据，只能照常入库
                        toCreate.add(row);
                        continue;
                    }
                    // QQ 与邮箱任一命中即视为重复：旧实现有 QQ 时只查 QQ，
                    // 邮箱与已存在成员相同也能再落一条，判定口径必须与两条索引一致。
                    String existing = qqKey != null && index.containsKey(qqKey)
                        ? index.get(qqKey)
                        : emailKey != null ? index.get(emailKey) : null;
                    if (existing != null) {
                        log.info("导入跳过重复成员: {} -> 已存在 {}", row.label(), existing);
                        skipped++;
                        continue;
                    }
                    // 同一份文件里的重复行同样要挡掉，否则一次导入就能造出两条一样的记录
                    if (qqKey != null) {
                        index.put(qqKey, row.label());
                    }
                    if (emailKey != null) {
                        index.put(emailKey, row.label());
                    }
                    toCreate.add(row);
                }
                int skippedRows = skipped;

                return Flux.fromIterable(toCreate)
                    .flatMap(this::createMember, BATCH_CONCURRENCY)
                    .collectList()
                    .map(outcomes -> {
                        List<ImportOutcome> all = new ArrayList<>(rejected);
                        all.addAll(outcomes);
                        return toImportResult(rows.size(), all, skippedRows);
                    });
            });
    }

    private Mono<ImportOutcome> createMember(ImportRow row) {
        return Mono.fromCallable(() -> {
                Member member = new Member();
                member.setSpec(row.spec());
                Metadata metadata = new Metadata();
                metadata.setName(generateMemberName(row.spec()));
                member.setMetadata(metadata);
                return member;
            })
            .flatMap(client::create)
            .thenReturn(ImportOutcome.ok(row.label()))
            .onErrorResume(e -> {
                // 只把「能给人看的原因」回传前端，异常类名与堆栈留在日志里
                log.warn("导入成员失败: label={}, displayName={}", row.label(),
                    row.spec().getDisplayName(), e);
                return Mono.just(ImportOutcome.failed(row.label(), friendlyError(e)));
            });
    }

    /**
     * 按行汇总导入结果。总数 = 提交行数 = 成功 + 失败 + 跳过。
     */
    private BatchOperationResult toImportResult(int total, List<ImportOutcome> outcomes, int skipped) {
        List<ImportOutcome> failedRows = outcomes.stream()
            .filter(outcome -> outcome.error() != null)
            .toList();
        int failed = failedRows.size();
        int success = outcomes.size() - failed;

        // 全失败（或全部跳过）时成员集合没有变化，不需要清列表缓存。
        if (success > 0) {
            memberFinder.evictCache();
        }

        if (failed == 0 && skipped == 0) {
            return BatchOperationResult.success(total);
        }

        List<String> failedLabels = failedRows.stream()
            .map(ImportOutcome::displayName)
            .toList();

        StringBuilder message = new StringBuilder();
        message.append(String.format("成功 %d", success));
        if (skipped > 0) {
            message.append(String.format("，跳过重复 %d", skipped));
        }
        if (failed > 0) {
            message.append(String.format("，失败 %d", failed));
            // 原因通常只有一两种，去重后最多列两条，避免消息过长
            String reasons = failedRows.stream()
                .map(ImportOutcome::error)
                .distinct()
                .limit(2)
                .collect(Collectors.joining("；"));
            if (!reasons.isBlank()) {
                message.append("：").append(reasons);
            }
        }

        return new BatchOperationResult(total, success, failed, failedLabels, message.toString());
    }

    /**
     * 判重索引：QQ 号与邮箱各自映射到已存在的资源名。
     *
     * <p>一次全量列出后建内存索引，而不是每行查一次库——导入是低频操作，
     * 全量一次的开销远小于 N 次查询，也不依赖尚未建立的字段索引。
     */
    private Mono<Map<String, String>> existingMemberIndex() {
        return client.listAll(Member.class, new ListOptions(), ExtensionUtil.defaultSort())
            .collectList()
            .map(members -> {
                Map<String, String> index = new HashMap<>();
                for (Member member : members) {
                    String name = member.getMetadata() != null
                        ? member.getMetadata().getName() : null;
                    if (name == null || member.getSpec() == null) {
                        continue;
                    }
                    String qq = trimToNull(member.getSpec().getQq());
                    if (qq != null) {
                        index.put("qq:" + qq, name);
                    }
                    String email = trimToNull(member.getSpec().getEmail());
                    if (email != null) {
                        index.put("email:" + email.toLowerCase(Locale.ROOT), name);
                    }
                }
                return index;
            });
    }

    private static String qqKey(Member.MemberSpec spec) {
        String qq = trimToNull(spec.getQq());
        return qq == null ? null : "qq:" + qq;
    }

    private static String emailKey(Member.MemberSpec spec) {
        String email = trimToNull(spec.getEmail());
        return email == null ? null : "email:" + email.toLowerCase(Locale.ROOT);
    }

    private static final java.util.regex.Pattern EMAIL_PATTERN =
        java.util.regex.Pattern.compile("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]+$");

    private static String validateRow(Member.MemberSpec spec) {
        String displayName = trimToNull(spec.getDisplayName());
        String qq = trimToNull(spec.getQq());
        String email = trimToNull(spec.getEmail());
        if (displayName == null) {
            return "缺少账号名称";
        }
        if (email != null && !EMAIL_PATTERN.matcher(email).matches()) {
            return "邮箱格式不正确";
        }
        // 防止脏 QQ 占用判重键（HALO-067）：纯数字 QQ 限定 4-12 位；
        // 兼容历史导入里「非法QQ@#」这类非数字脏值（由 generateMemberName 清洗资源名）。
        if (qq != null && (qq.matches("\\d+") && !qq.matches("\\d{4,12}"))) {
            return "QQ号格式不正确";
        }
        return null;
    }

    /** JSON 字段取值：缺失或 JSON null 一律返回 null，避免 NullNode.asText() 变成字符串 "null"。 */
    private static String jsonText(com.fasterxml.jackson.databind.JsonNode node, String field) {
        var value = node.get(field);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        String text = value.asText();
        return text == null || "null".equals(text) ? null : text;
    }

    /**
     * 生成资源名。
     *
     * <p>旧实现直接取原始 QQ / 邮箱拼时间戳，QQ 填成 {@code 非法QQ@#} 就会把
     * {@code @#} 和中文写进 {@code metadata.name}。这个名字同时是 URL 路径片段，
     * 之后删除必须先手工 URL 编码，否则 404。这里统一按白名单清洗并截断。
     */
    private static String generateMemberName(Member.MemberSpec spec) {
        String base = trimToNull(spec.getQq());
        if (base == null) {
            base = trimToNull(spec.getEmail());
        }
        if (base == null) {
            base = trimToNull(spec.getDisplayName());
        }
        if (base == null) {
            base = "member";
        }
        String sanitized = base.toLowerCase(Locale.ROOT)
            .replaceAll(NAME_ILLEGAL_CHARS, "-")
            .replaceAll("-{2,}", "-")
            .replaceAll("^-+|-+$", "");
        if (sanitized.isEmpty()) {
            // 纯中文名 / 纯符号在清洗后什么都不剩，用原始串的哈希留个线索，
            // 至少同一个名字每次生成的前缀一致，排查时能对上人
            sanitized = "m" + Integer.toHexString(base.hashCode() & 0x7fffffff);
        }
        // 毫秒时间戳不足以保证唯一：同一批导入里 QQ 相同、名字也相同的记录会撞名，
        // 后一条直接覆盖前一条。补一段随机 UUID，批量导入才算真的"批量"。
        String suffix = "-" + System.currentTimeMillis()
            + "-" + UUID.randomUUID().toString().substring(0, 8);
        int keep = Math.max(1, NAME_MAX_LENGTH - suffix.length());
        if (sanitized.length() > keep) {
            sanitized = sanitized.substring(0, keep);
        }
        return sanitized + suffix;
    }

    /**
     * 把异常翻译成可以给用户看的一句话。
     *
     * <p>直接把 {@code e.getMessage()} 回传前端会带出内部类名
     * （如 {@code Cannot invoke "java.lang.String.replaceAll(...)" because ... is null}），
     * 既没意义也是信息泄露。
     */
    private static String friendlyError(Throwable e) {
        if (e instanceof IllegalArgumentException && e.getMessage() != null
            && !e.getMessage().isBlank()) {
            return e.getMessage();
        }
        if (e instanceof NullPointerException) {
            return "数据格式不完整，必填字段缺失";
        }
        String message = e.getMessage();
        if (message != null && message.contains("already exists")) {
            return "同名成员已存在";
        }
        return "写入失败，请检查数据格式后重试";
    }

    private static String rowLabel(Member.MemberSpec spec, int index) {
        String displayName = trimToNull(spec.getDisplayName());
        if (displayName != null) {
            return displayName;
        }
        String qq = trimToNull(spec.getQq());
        if (qq != null) {
            return qq;
        }
        String email = trimToNull(spec.getEmail());
        if (email != null) {
            return email;
        }
        return "第 " + index + " 行";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 清洗导入的 CSV 文本：去掉 UTF-8 BOM，并把换行统一成 {@code \n}。
     *
     * <p>公式前缀（{@code = + - @}）<b>不在这里处理</b>。导入端的职责是保真落库，
     * 这个阶段改写首字符会把 {@code -张三} 这类合法名字变成 {@code '-张三}；
     * 需要中和的时机是「把库里的数据写成 CSV 给表格软件打开」，由
     * {@link #escapeCsv} / {@link #escapeCsvFormula} 在导出时完成。
     */
    private static String sanitizeCsvText(String csvData) {
        if (csvData == null || csvData.isEmpty()) {
            return csvData;
        }
        String text = stripBom(csvData);
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    private static String stripBom(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return value.charAt(0) == '\ufeff' ? value.substring(1) : value;
    }

    /**
     * 导出 CSV 时对单元格做公式前缀转义，避免导出的表格被 Excel 当成公式执行。
     */
    private static String escapeCsvFormula(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@'
            || first == '\t' || first == '\r') {
            return "'" + value;
        }
        return value;
    }

    /** 解析完整 CSV 文本为记录列表（支持引号转义与引号内换行，兼容 CRLF / LF）。 */
    private static List<List<String>> parseCsvRecords(String text) {
        List<List<String>> records = new ArrayList<>();
        List<String> row = new ArrayList<>();
        var current = new StringBuilder();
        boolean inQuotes = false;
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(c);
                }
                any = true;
            } else if (c == '"' && current.length() == 0) {
                // 只有字段开头的引号才开启引用字段；字段中间的裸引号按字面量处理，
                // 否则一个落单的 " 会把后续逗号/换行全部吞进同一字段（HALO-066/198）
                inQuotes = true;
                any = true;
            } else if (c == ',') {
                row.add(current.toString());
                current.setLength(0);
                any = true;
            } else if (c == '\r') {
                // 忽略行尾 CR，兼容 CRLF
            } else if (c == '\n') {
                row.add(current.toString());
                current.setLength(0);
                records.add(row);
                row = new ArrayList<>();
                any = false;
            } else {
                current.append(c);
                any = true;
            }
        }
        if (inQuotes) {
            // 未闭合引号会让余下整份文件被吞成一条记录，必须显式报错而不是静默丢行（HALO-198）
            throw new IllegalArgumentException(
                "CSV 第 " + (records.size() + 1) + " 行存在未闭合的引号，请检查该行后重新导入");
        }
        if (any || current.length() > 0 || !row.isEmpty()) {
            row.add(current.toString());
            records.add(row);
        }
        return records;
    }

    private static String[] parseCsvLine(String line) {
        var records = parseCsvRecords(line == null ? "" : line);
        if (records.isEmpty()) {
            return new String[]{""};
        }
        return records.get(0).toArray(new String[0]);
    }

    /**
     * CSV 字段转义
     */
    private static String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        // 先中和公式前缀：导出的 CSV 会被人用表格软件打开，
        // 以 = + - @ 开头的单元格在 Excel 里会被当成公式执行（CSV 注入）
        String safe = escapeCsvFormula(value);
        // 再处理分隔符：包含逗号、引号或换行符时用引号包裹并转义引号
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    /**
     * 一行待导入的数据。
     *
     * @param label 对外回报用的行标识（优先账号名称，其次 QQ / 邮箱，最后行号）
     * @param spec 已解析的成员数据
     */
    private record ImportRow(String label, Member.MemberSpec spec) {
    }

    /**
     * 一行的导入结果。只带「给用户看的名字」和失败原因——落库后的
     * {@code metadata.name} 是另一个名字域，汇总时用不上，就不往里塞了。
     */
    private record ImportOutcome(String displayName, String error) {

        static ImportOutcome ok(String displayName) {
            return new ImportOutcome(displayName, null);
        }

        static ImportOutcome failed(String displayName, String error) {
            return new ImportOutcome(displayName, error);
        }
    }
}
