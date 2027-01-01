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
 *   <li>手机端兜底：{@code <本站外部地址>/q/<QQ>} 短链（二维码码点更疏、更易扫），
 *       由 {@code /q/{qq}} 路由 302 到 {@code ti.qq.com} 官方中转页拉起手机 QQ 资料卡（微信内也可唤起）；</li>
 *   <li>电脑端兜底：{@code tencent://ntqq-open?...}，直接打开新版 QQ（NTQQ）迷你资料卡。
 *       该协议手机端打不开，因此电脑与手机必须分别给链接，模板无脚本时默认输出手机 https 链接。</li>
 * </ul>
 */
public final class QqContactLinks {

    private static final Pattern QQ_NUMBER = Pattern.compile("^\\d{5,12}$");

    /**
     * 手机端兜底短链前缀：绝不硬编码第三方域名（HALO-063），
     * 只由 {@code MemberLinkBaseInitializer} 按本站 ExternalLinkProcessor 动态注入。
     * 未配置外部地址时返回空串，宁可不生成兜底短链也不把其它部署的访客跳到别的站点。
     */
    public static volatile String MOBILE_FALLBACK_PREFIX = "";

    /** 动态站点基址提供者（由 MemberLinkBaseInitializer 注册，配置变更后自动生效）。 */
    private static volatile java.util.function.Supplier<String> siteBaseSupplier;
    private static volatile long siteBaseCachedAt;
    private static volatile String siteBaseCached = "";
    private static final long SITE_BASE_TTL_MS = 60_000L;
    /** 解析失败时的短暂负缓存，避免每次生成短链都同步重试拖慢请求（HALO-197）。 */
    private static final long FAILURE_COOLDOWN_MS = 5_000L;
    private static volatile long lastFailureAt;

    /** 供启动时按站点真实域名覆盖短链前缀；只接受 http(s) 绝对地址，自动补齐结尾斜杠。 */
    public static void useSiteBase(String siteBase) {
        String value = StringUtils.trimToNull(siteBase);
        if (value != null && !isAbsoluteHttpBase(value)) {
            value = null;
        }
        MOBILE_FALLBACK_PREFIX = value == null ? ""
            : (value.endsWith("/") ? value : value + "/");
        siteBaseCached = "";
        siteBaseCachedAt = 0L;
        lastFailureAt = 0L;
    }

    /** 相对路径（如 /q/）或非 http(s) 基址绝不用于生成短链（HALO-197）。 */
    public static boolean isAbsoluteHttpBase(String value) {
        String text = StringUtils.trimToNull(value);
        if (text == null) {
            return false;
        }
        try {
            var uri = java.net.URI.create(text);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && StringUtils.isNotBlank(uri.getHost());
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /**
     * 注册动态基址提供者：生成短链时按需刷新（60 秒缓存），改站点外部地址后无需重启即可生效；
     * 提供者返回空或异常时保留上一个有效值，期间 5 秒内不重复同步重试（HALO-197）。
     * 传 {@code null} 清空缓存（供测试与停用重置）。
     */
    public static void setSiteBaseSupplier(java.util.function.Supplier<String> supplier) {
        siteBaseSupplier = supplier;
        siteBaseCached = "";
        siteBaseCachedAt = 0L;
        lastFailureAt = 0L;
    }

    private static String currentPrefix() {
        var supplier = siteBaseSupplier;
        if (supplier == null) {
            return MOBILE_FALLBACK_PREFIX;
        }
        long now = System.currentTimeMillis();
        // 负缓存与是否已有有效值无关：刚失败过 5 秒内不再逐请求同步重试（HALO-197）
        if (now - lastFailureAt < FAILURE_COOLDOWN_MS) {
            return siteBaseCached.isEmpty() ? MOBILE_FALLBACK_PREFIX : siteBaseCached;
        }
        if (siteBaseCachedAt == 0L || now - siteBaseCachedAt > SITE_BASE_TTL_MS) {
            synchronized (QqContactLinks.class) {
                now = System.currentTimeMillis();
                if (now - lastFailureAt < FAILURE_COOLDOWN_MS) {
                    return siteBaseCached.isEmpty() ? MOBILE_FALLBACK_PREFIX : siteBaseCached;
                }
                if (siteBaseCachedAt == 0L || now - siteBaseCachedAt > SITE_BASE_TTL_MS) {
                    try {
                        String value = StringUtils.trimToNull(supplier.get());
                        if (isAbsoluteHttpBase(value)) {
                            siteBaseCached = value.endsWith("/") ? value : value + "/";
                            siteBaseCachedAt = now;
                            lastFailureAt = 0L;
                        } else {
                            lastFailureAt = now;
                        }
                    } catch (RuntimeException ignored) {
                        lastFailureAt = now;
                    }
                }
            }
        }
        if (!siteBaseCached.isEmpty()) {
            return siteBaseCached;
        }
        return MOBILE_FALLBACK_PREFIX;
    }

    /**
     * 短链 302 落地目标前缀：ti.qq.com 官方中转页（内层完整标准转义），
     * 保留 src_type=web/version=1.0 入口标识与 uin，去掉渠道统计 source=2（真机已验证可拉起资料卡）。
     */
    public static final String MOBILE_LAUNCH_TARGET_PREFIX =
        "https://ti.qq.com/open_qq/index2.html?url=mqqapi%3A%2F%2Fuserprofile%2Ffriend_profile_card%3Fsrc_type%3Dweb%26version%3D1.0%26uin%3D";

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

    /** 只有 QQ 号时的手机端兜底链接；QQ 无效或未配置本站基址时返回空串 */
    public static String mobileFallbackForQq(String qq) {
        String normalized = normalizeQq(qq);
        String prefix = currentPrefix();
        return normalized.isEmpty() || prefix.isEmpty() ? "" : prefix + normalized;
    }

    /** 短链 /q/{qq} 302 跳转的完整落地 URL；QQ 无效时返回空串 */
    public static String mobileLaunchTarget(String qq) {
        String normalized = normalizeQq(qq);
        return normalized.isEmpty() ? "" : MOBILE_LAUNCH_TARGET_PREFIX + normalized;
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
