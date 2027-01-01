package run.halo.members.vo;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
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
            .metadata(copyMetadata(metadata))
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
     * 模板/Finder 可见的元数据副本：剔除认领令牌摘要等敏感注解（HALO-049/063），
     * 其余注解（审核动作、学校、排序等）保留供主题与后台使用。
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
                if (key != null && key.startsWith("member.plugin.halo.run/claim-token")) {
                    return;
                }
                annotations.put(key, value);
            });
            copied.setAnnotations(annotations);
        }
        return copied;
    }

    private static MetadataOperator copyMetadata(MetadataOperator source) {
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
            copied.setAnnotations(new java.util.HashMap<>(source.getAnnotations()));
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
