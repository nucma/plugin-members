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

    /** 缓存旁路参数：只有这些字段才视为缓存键的一部分，其余随机参数不影响命中。 */
    private static final Set<String> VOLATILE_QUERY_KEYS = Set.of("t", "ts", "_", "r", "rand");

    /**
     * 规范化缓存键：主机小写 + 路径 + 全部非易变查询参数（按名称排序）。
     *
     * <p>只保留白名单参数会让「仅非白名单参数不同」的两个头像撞到同一缓存键而串图（HALO-194）；
     * 因此保留除 {@code t} 等纯缓存破坏参数外的所有参数；{@code t} 这类随机时间戳不参与键，
     * 避免同一头像靠随机参数无限绕缓存（HALO-193）。</p>
     */
    public static String cacheKey(URI uri) {
        StringBuilder key = new StringBuilder();
        String host = uri.getHost();
        key.append(host == null ? "" : host.toLowerCase(Locale.ROOT));
        key.append(uri.getPath() == null ? "" : uri.getPath());
        String query = uri.getRawQuery();
        if (query != null && !query.isBlank()) {
            java.util.List<String> kept = new java.util.ArrayList<>();
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                String name = eq < 0 ? part : part.substring(0, eq);
                if (name.isEmpty() || VOLATILE_QUERY_KEYS.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                kept.add(part);
            }
            java.util.Collections.sort(kept);
            if (!kept.isEmpty()) {
                key.append('?').append(String.join("&", kept));
            }
        }
        return key.toString();
    }
}
