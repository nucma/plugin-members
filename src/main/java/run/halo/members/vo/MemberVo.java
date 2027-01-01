package run.halo.members.vo;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataOperator;
import run.halo.members.Member;
import run.halo.members.utils.AvatarUtils;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.QqContactLinks;

/**
 * 成员视图对象
 * @since 1.0.0
 */
@Data
@Builder
@Slf4j
public class MemberVo {

    private MetadataOperator metadata;

    private Member.MemberSpec spec;

    /**
     * 预解析好的加入时间，仅用于排序。
     *
     * <p>以前比较器每比较一对成员就解析一次日期，1000 名成员约 2 万次解析（实测 255ms），
     * 且纯日期格式会先后抛两次异常、每次都打一条 warn。这里在转换时解析一次并缓存到字段上，
     * 比较器只读字段（实测 14ms），日志也不再随比较次数增长。
     *
     * <p>值缺失或无法解析时回退为创建时间，与旧行为保持一致。
     */
    private Instant joinedAtTs;

    /**
     * 生效邮箱：登记了用自己的，没登记时由 QQ 号推导（{@code <QQ号>@qq.com}）。
     *
     * <p>本插件的约定是成员只登记 QQ 号，邮箱本来就从 QQ 号派生。所以对外提供
     * 「这个成员的邮箱是什么」时应当直接给这个值，而不是给 null 再让调用方自己猜
     * 是不是要走 QQ 邮箱。既没邮箱也没有有效 QQ 号时为空字符串。
     *
     * <p>匿名可读的视图（{@code MemberPublicEndpoint.toPublicView}）会重新构造
     * MemberVo，不会带上这个字段，公开接口不受影响。
     */
    private String email;

    /**
     * 生效头像：登记了用自己的，没登记时用 QQ 头像（{@code q1.qlogo.cn}）。
     * 同上，公开视图不会带出去。
     */
    private String avatar;

    /**
     * 加好友最终链接（手机 https 形态，也是无脚本环境的默认 href）：
     * 有 qm.qq.com 主链接用主链接，没有但有 QQ 号时用 ti.qq.com 兜底链接。
     * 由插件统一计算，不写回 spec.qqFriendLink。
     */
    private String contactUrl;

    /** 手机端加好友链接（同 contactUrl，单独命名方便模板直接表达设备语义） */
    private String contactMobileUrl;

    /** 电脑端加好友链接：有主链接用主链接，没有但有 QQ 号时用 tencent://ntqq-open 兜底 */
    private String contactPcUrl;

    /** 是否使用了 QQ 号兜底链接（true 表示成员尚未填 qm.qq.com 主链接） */
    private Boolean contactFallback;

    public static MemberVo from(Member member) {
        var spec = member.getSpec();
        String qqFriendLink = spec == null ? null : spec.getQqFriendLink();
        String qq = spec == null ? null : spec.getQq();
        return MemberVo.builder()
            .metadata(sanitizeMetadata(member.getMetadata()))
            .spec(spec)
            .joinedAtTs(resolveJoinedAt(member))
            .email(spec == null ? "" : EmailUtils.resolveEmail(spec.getEmail(), spec.getQq()))
            .avatar(resolveAvatar(spec))
            .contactUrl(QqContactLinks.mobileUrl(qqFriendLink, qq))
            .contactMobileUrl(QqContactLinks.mobileUrl(qqFriendLink, qq))
            .contactPcUrl(QqContactLinks.pcUrl(qqFriendLink, qq))
            .contactFallback(QqContactLinks.isFallback(qqFriendLink, qq))
            .build();
    }

    /**
     * 返回一份独立副本（含 metadata 与 spec 的拷贝）：调用方（主题模板/后台）拿到后可随意
     * 修改，不会写穿到 Finder 缓存里的共享实例。
     */
    public MemberVo copy() {
        return MemberVo.builder()
            .metadata(sanitizeMetadata(metadata))
            .spec(copySpec(spec))
            .joinedAtTs(joinedAtTs)
            .email(email)
            .avatar(avatar)
            .contactUrl(contactUrl)
            .contactMobileUrl(contactMobileUrl)
            .contactPcUrl(contactPcUrl)
            .contactFallback(contactFallback)
            .build();
    }

    /**
     * 面向主题模板与匿名接口的展示视图（HALO-049/063）：
     * 只保留渲染成员卡所需字段的白名单，邮箱、QQ 号、认领令牌、任意注解以及
     * remark/description/website/origin 等自由文本一律不透出；
     * 保留字段若携带明文 QQ 号或邮箱地址也同样剔除，杜绝通过
     * contactUrl/avatar/background/remark 绕过脱敏。
     */
    public MemberVo publicView() {
        var source = copySpec(spec);
        String normalizedQq = source == null ? "" : QqContactLinks.normalizeQq(source.getQq());
        String qqFriendLink = null;
        String avatarUrl = null;
        if (source != null) {
            var publicSpec = new Member.MemberSpec();
            // MemberSpec.status 默认 PENDING，公开视图显式置空避免带出审核状态
            publicSpec.setStatus(null);
            // 白名单：仅公开展示字段，remark/description/website/origin/status/email/qq 全部丢弃
            publicSpec.setDisplayName(safeFreeText(source.getDisplayName(), normalizedQq));
            publicSpec.setSchool(safeFreeText(source.getSchool(), normalizedQq));
            publicSpec.setSchoolAlias(safeFreeText(source.getSchoolAlias(), normalizedQq));
            publicSpec.setGroupName(safeFreeText(source.getGroupName(), normalizedQq));
            publicSpec.setJoinedAt(source.getJoinedAt());
            publicSpec.setSortOrder(source.getSortOrder());
            publicSpec.setPriority(source.getPriority());
            publicSpec.setBadgeStyle(source.getBadgeStyle());
            publicSpec.setVerified(source.getVerified());
            publicSpec.setVerifiedStyle(source.getVerifiedStyle());
            qqFriendLink = safeFreeText(source.getQqFriendLink(), normalizedQq);
            avatarUrl = safeFreeText(source.getAvatar(), normalizedQq);
            publicSpec.setQqFriendLink(qqFriendLink);
            publicSpec.setAvatar(avatarUrl);
            publicSpec.setBackground(safeFreeText(source.getBackground(), normalizedQq));
            source = publicSpec;
        }
        Metadata metadata = new Metadata();
        MetadataOperator fromMetadata = sanitizeMetadata(this.metadata);
        if (fromMetadata != null) {
            metadata.setName(fromMetadata.getName());
            metadata.setVersion(fromMetadata.getVersion());
            metadata.setCreationTimestamp(fromMetadata.getCreationTimestamp());
            metadata.setDeletionTimestamp(fromMetadata.getDeletionTimestamp());
            if (fromMetadata.getLabels() != null) {
                metadata.setLabels(new java.util.HashMap<>(fromMetadata.getLabels()));
            }
        }
        // 显式空注解：保证脱敏视图序列化后也没有任何 annotations 键
        metadata.setAnnotations(new java.util.HashMap<>());
        return MemberVo.builder()
            .metadata(metadata)
            .spec(source)
            .joinedAtTs(joinedAtTs)
            .email(null)
            .avatar(avatarUrl)
            .contactUrl(QqContactLinks.mobileUrl(qqFriendLink, null))
            .contactMobileUrl(QqContactLinks.mobileUrl(qqFriendLink, null))
            .contactPcUrl(QqContactLinks.pcUrl(qqFriendLink, null))
            .contactFallback(false)
            .build();
    }

    private static final java.util.regex.Pattern EMAIL_IN_TEXT =
        java.util.regex.Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    /** 自由文本字段：含明文 QQ 号或邮箱地址时一律剔除，避免匿名视图泄露联系方式。 */
    private static String safeFreeText(String value, String normalizedQq) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (!normalizedQq.isEmpty() && value.contains(normalizedQq)) {
            return null;
        }
        if (EMAIL_IN_TEXT.matcher(value).find()) {
            return null;
        }
        return value;
    }

    /**
     * 面向「成员查看」只读角色的裁剪 DTO（HALO-049）：
     * 保留后台只读列表需要的名称/学校/状态/分组/时间，去掉邮箱、QQ、好友链接、
     * 头像与全部 annotations（含认领令牌摘要等敏感注解）。
     */
    public MemberVo redactedForView() {
        var visible = publicView();
        var redactedSpec = copySpec(visible.getSpec());
        if (redactedSpec != null) {
            redactedSpec.setQqFriendLink(null);
            redactedSpec.setAvatar(null);
        }
        return MemberVo.builder()
            .metadata(visible.getMetadata())
            .spec(redactedSpec)
            .joinedAtTs(visible.getJoinedAtTs())
            .build();
    }

    /** 允许透出到 DTO 的非敏感注解白名单；其余（含 claim-token 摘要与任意自定义注解）一律剔除。 */
    private static final java.util.Set<String> SAFE_ANNOTATIONS = java.util.Set.of(
        "member.plugin.halo.run/review-action",
        "member.plugin.halo.run/review-description",
        "member.plugin.halo.run/offline-at",
        "member.plugin.halo.run/offline-reason",
        "member.plugin.halo.run/offline-source");
    // claim-profile-pending 属于未复核的拟改资料，绝不进入公开白名单（HALO-196/247）

    /**
     * 模板/Finder 可见的元数据副本：只保留白名单注解（HALO-049/063），
     * 认领令牌摘要与任意其它注解不会经 VO 外泄。
     */
    private static MetadataOperator sanitizeMetadata(MetadataOperator source) {
        if (source == null) {
            return null;
        }
        var copied = new run.halo.app.extension.Metadata();
        copied.setName(source.getName());
        copied.setVersion(source.getVersion());
        copied.setCreationTimestamp(source.getCreationTimestamp());
        copied.setDeletionTimestamp(source.getDeletionTimestamp());
        if (source.getLabels() != null) {
            copied.setLabels(new java.util.HashMap<>(source.getLabels()));
        }
        if (source.getAnnotations() != null) {
            var annotations = new java.util.HashMap<String, String>();
            source.getAnnotations().forEach((key, value) -> {
                if (key != null && SAFE_ANNOTATIONS.contains(key)) {
                    annotations.put(key, value);
                }
            });
            copied.setAnnotations(annotations);
        }
        return copied;
    }

    private static Member.MemberSpec copySpec(Member.MemberSpec source) {
        if (source == null) {
            return null;
        }
        var copied = new Member.MemberSpec();
        org.springframework.beans.BeanUtils.copyProperties(source, copied);
        return copied;
    }

    private static String resolveAvatar(Member.MemberSpec spec) {
        if (spec == null) {
            return "";
        }
        var avatar = spec.getAvatar();
        if (avatar != null && !avatar.isBlank()) {
            return avatar;
        }
        var qqAvatar = AvatarUtils.defaultQqAvatar(spec.getQq());
        return qqAvatar == null ? "" : qqAvatar;
    }

    private static Instant resolveJoinedAt(Member member) {
        var spec = member.getSpec();
        if (spec != null && spec.getJoinedAt() != null && !spec.getJoinedAt().isBlank()) {
            String raw = spec.getJoinedAt().trim();
            Instant parsed = parseInstant(raw);
            if (parsed == null) {
                parsed = parseLocalDateTime(raw);
            }
            if (parsed != null) {
                return parsed;
            }
            // 只在转换时记一次 debug：若留在比较器里，一条脏数据就能把日志刷满
            log.debug("成员 {} 的 joinedAt 无法解析: {}，回退为创建时间",
                member.getMetadata() == null ? "?" : member.getMetadata().getName(), raw);
        }
        return member.getMetadata() != null ? member.getMetadata().getCreationTimestamp() : null;
    }

    private static Instant parseInstant(String raw) {
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Instant parseLocalDateTime(String raw) {
        try {
            return LocalDateTime.parse(raw).atZone(ZoneId.systemDefault()).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }
}
