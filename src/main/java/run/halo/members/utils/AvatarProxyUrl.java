package run.halo.members.utils;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 头像代理的地址白名单。
 * <p>
 * 浏览器把跨域图片画进画布时要求 CORS，而腾讯的 QQ 头像 CDN 不返回
 * {@code Access-Control-Allow-Origin}，<code>&lt;img&gt;</code> 能显示、画布却拿不到像素，
 * 导出的工作证图片上就只剩一个占位字母。这里给前端一个有地址白名单的服务端代理，
 * 让它以同源地址取到头像字节。
 * <p>
 * 白名单是硬约束：只允许 QQ 头像的固定主机与固定路径，禁止改协议、改端口、
 * 携带 userinfo 或跳转到别处，避免匿名接口被当成通用的 SSRF 跳板。
 */
public final class AvatarProxyUrl {

    /** QQ 头像实际会出现的几个主机，其余一律拒绝。 */
    private static final Set<String> ALLOWED_HOSTS = Set.of(
        "q1.qlogo.cn",
        "q2.qlogo.cn",
        "q3.qlogo.cn",
        "q.qlogo.cn",
        "thirdqq.qlogo.cn");

    /** 只有这两个路径提供头像图片。 */
    private static final Set<String> ALLOWED_PATHS = Set.of("/g", "/headimg_dl");

    /** 头像地址本身的长度上限，挡住超长参数刷日志。 */
    private static final int MAX_URL_LENGTH = 512;

    private AvatarProxyUrl() {
    }

    /**
     * 校验并归一化待代理的头像地址。
     *
     * @param raw 前端传来的原始地址
     * @return 通过白名单的 URI；不合法时返回 {@link Optional#empty()}
     */
    public static Optional<URI> resolve(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String value = raw.trim();
        if (value.isEmpty() || value.length() > MAX_URL_LENGTH) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException error) {
            return Optional.empty();
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return Optional.empty();
        }
        String host = uri.getHost();
        if (host == null || !ALLOWED_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
            return Optional.empty();
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            return Optional.empty();
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return Optional.empty();
        }
        if (uri.getPath() == null || !ALLOWED_PATHS.contains(uri.getPath())) {
            return Optional.empty();
        }
        String query = uri.getRawQuery();
        if (query == null || query.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(uri);
    }

    /** 真正决定头像图片的语义参数白名单；其余随机参数既不串图也不参与缓存键（HALO-194）。 */
    private static final Set<String> IMAGE_QUERY_KEYS = Set.of(
        "s", "size", "uin", "uins", "dst_uin", "src_uin", "b", "nk", "dsttype", "type",
        "aid", "ver", "k", "spec");

    /** 缓存键中允许的参数值形态：挡住任意长/含分隔符的注入值（HALO-061）。 */
    private static final java.util.regex.Pattern SAFE_VALUE =
        java.util.regex.Pattern.compile("^[A-Za-z0-9._~=-]{0,64}$");

    /**
     * 规范化缓存键：主机小写 + 路径 + 全部查询参数（按名称排序）。
     *
     * <p>未知参数或非常规取值会改变上游返回的图片，绝不能从缓存键里丢弃，
     * 否则不同头像会串图（HALO-194）。这类请求由 {@link #cacheKey(URI)} 返回空，
     * 调用方绕过缓存直接回源；单飞仍用 {@link #flightKey(URI)} 隔离。</p>
     */
    public static String flightKey(URI uri) {
        StringBuilder key = new StringBuilder();
        String host = uri.getHost();
        key.append(host == null ? "" : host.toLowerCase(Locale.ROOT));
        key.append(uri.getPath() == null ? "" : uri.getPath());
        String query = uri.getRawQuery();
        if (query != null && !query.isBlank()) {
            java.util.List<String> parts = java.util.Arrays.asList(query.split("&"));
            java.util.Collections.sort(parts);
            key.append('?').append(String.join("&", parts));
        }
        return key.toString();
    }

    /**
     * 可缓存的规范化键：仅当所有查询参数都在语义白名单且取值形态安全时返回；
     * 只要出现未知参数或非常规值就返回 {@link Optional#empty()}，要求调用方绕过缓存，
     * 避免「丢弃未知参数」导致不同头像复用同一缓存条目串图（HALO-194）。
     */
    public static Optional<String> cacheKey(URI uri) {
        String query = uri.getRawQuery();
        if (query != null && !query.isBlank()) {
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                String name = eq < 0 ? part : part.substring(0, eq);
                String value = eq < 0 ? "" : part.substring(eq + 1);
                if (!IMAGE_QUERY_KEYS.contains(name.toLowerCase(Locale.ROOT))
                    || !SAFE_VALUE.matcher(value).matches()) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(flightKey(uri));
    }
}
