package run.halo.members.utils;

import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

/**
 * 成员加好友链接解析（主链接优先，QQ 号兜底）。
 *
 * <p>只依赖成员自己的 {@code spec.qqFriendLink} 与 {@code spec.qq} 即时计算，
 * 不把拼出来的兜底链接写回数据库：
 * <ul>
 *   <li>{@code spec.qqFriendLink} 始终只存成员上传/手填的 qm.qq.com 主链接，
 *       「补全好友链接」邮件、认领页与 MCP 的 hasFriendLink 判定继续看它是否为空；</li>
 *   <li>手机端兜底：{@code https://ti.qq.com/open_qq/index2.html?url=mqqapi://...uin=<QQ>}，
 *       官方中转页拉起手机 QQ 资料卡（微信内也可唤起）；</li>
 *   <li>电脑端兜底：{@code tencent://ntqq-open?...}，直接打开新版 QQ（NTQQ）迷你资料卡。
 *       该协议手机端打不开，因此电脑与手机必须分别给链接，模板无脚本时默认输出手机 https 链接。</li>
 * </ul>
 */
public final class QqContactLinks {

    private static final Pattern QQ_NUMBER = Pattern.compile("^\\d{5,12}$");

    public static final String MOBILE_FALLBACK_PREFIX =
        "https://ti.qq.com/open_qq/index2.html?url=mqqapi%3A%2F%2Fuserprofile%2Ffriend_profile_card%3Fsrc_type%3Dweb%26version%3D1.0%26source%3D2%26uin%3D";

    public static final String PC_FALLBACK_PREFIX =
        "tencent://ntqq-open?subCmd=profile&action=openMiniBuddyProfile&actionParams=%7B%22uin%22%3A%22";

    public static final String PC_FALLBACK_SUFFIX =
        "%22%2C%22sourceType%22%3A%22QrCodeShareBuddyLink%22%7D";

    private QqContactLinks() {
    }

    /** 只认 5–12 位纯数字 QQ 号，避免脏值拼进链接或协议参数 */
    public static String normalizeQq(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        return QQ_NUMBER.matcher(value).matches() ? value : "";
    }

    /** 只有 QQ 号时的手机端兜底链接；QQ 无效时返回空串 */
    public static String mobileFallbackForQq(String qq) {
        String normalized = normalizeQq(qq);
        return normalized.isEmpty() ? "" : MOBILE_FALLBACK_PREFIX + normalized;
    }

    /** 只有 QQ 号时的电脑端兜底链接；QQ 无效时返回空串 */
    public static String pcFallbackForQq(String qq) {
        String normalized = normalizeQq(qq);
        return normalized.isEmpty() ? "" : PC_FALLBACK_PREFIX + normalized + PC_FALLBACK_SUFFIX;
    }

    /** 手机端最终可用链接：qm.qq.com 主链接优先，为空时用 ti.qq.com 兜底 */
    public static String mobileUrl(String qqFriendLink, String qq) {
        String primary = StringUtils.trimToNull(qqFriendLink);
        return primary != null ? primary : mobileFallbackForQq(qq);
    }

    /** 电脑端最终可用链接：qm.qq.com 主链接优先，为空时用 NTQQ 协议兜底 */
    public static String pcUrl(String qqFriendLink, String qq) {
        String primary = StringUtils.trimToNull(qqFriendLink);
        return primary != null ? primary : pcFallbackForQq(qq);
    }

    /** 是否走了 QQ 号兜底（没有填主链接、但有合法 QQ 号） */
    public static boolean isFallback(String qqFriendLink, String qq) {
        return StringUtils.isBlank(qqFriendLink) && !normalizeQq(qq).isEmpty();
    }
}
