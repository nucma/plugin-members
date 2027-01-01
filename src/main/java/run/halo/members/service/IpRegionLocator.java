package run.halo.members.service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.lionsoul.ip2region.xdb.Searcher;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * IP 归属地查询：供成员页把访客所在省/市对应的分组标签排到前面。
 *
 * <p>不用晚安插件同源的境外 ip-api.com（国内电脑端访问不稳、按服务端 IP 45 次/分钟限流，
 * 超量后大批访客都识别失败）。改为分层策略：
 * <ol>
 *   <li>IPv4 首选随包内置的 ip2region 离线库：本地内存查询（毫秒级），不限流、不依赖外网；</li>
 *   <li>IPv4 离线库未收录时再走国内太平洋 pconline（GBK JSON）→ ipwho.is 兜底；</li>
 *   <li>IPv6 公网地址走 ipwho.is（支持 IPv6 且 lang=zh-CN 返回中文省市，pconline 不支持 IPv6 参数查询）。</li>
 * </ol>
 * 私网/回环/保留段 IP 不查询；任何异常一律返回 {@link Optional#empty()}，页面回退普通排序。</p>
 */
@Slf4j
@Component
public class IpRegionLocator {

    public record IpRegion(String province, String city) {}

    private record CachedRegion(Optional<IpRegion> value, long expiresAtMillis) {}

    private static final Charset GBK = Charset.forName("GBK");
    private static final long SUCCESS_TTL_MS = Duration.ofHours(24).toMillis();
    private static final long FAILURE_TTL_MS = Duration.ofMinutes(3).toMillis();
    private static final int MAX_CACHE_SIZE = 10_000;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(1200))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, CachedRegion> cache = new ConcurrentHashMap<>();

    private volatile Searcher offlineSearcher;
    private volatile boolean offlineInitAttempted;

    /** 后台设置同步值；null 表示未配置，由 JVM 参数/环境变量决定。 */
    private static volatile Boolean settingsRemoteLookup;

    /** 由后台设置定时同步「第三方 IP 归属地查询」开关（默认关闭）。 */
    public static void setRemoteLookupFromSettings(Boolean enabled) {
        settingsRemoteLookup = enabled;
    }

    /** 日志脱敏：不记录完整访客 IP（HALO-085）。 */
    static String maskIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return "***";
        }
        String value = ip.trim();
        int colon = value.indexOf(':');
        if (colon > 0) {
            return value.substring(0, Math.min(colon, 4)) + ":****";
        }
        int dot = value.indexOf('.');
        return dot > 0 ? value.substring(0, dot) + ".*.*.*" : "***";
    }

    /** 查询省/市归属地；私网 IP、网络异常、超时或查询不到均返回 Optional.empty()。 */
    public Mono<Optional<IpRegion>> locate(String ip) {
        if (!isUsablePublicIp(ip)) {
            return Mono.just(Optional.empty());
        }
        String key = ip.trim();
        long now = System.currentTimeMillis();
        CachedRegion hit = cache.get(key);
        if (hit != null) {
            if (hit.expiresAtMillis() > now) {
                return Mono.just(hit.value());
            }
            cache.remove(key, hit);
        }
        return Mono.fromCallable(() -> doLocate(key))
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(Duration.ofSeconds(4))
            .onErrorResume(error -> {
                log.debug("IP 归属地查询未成功（{}）：{}", maskIp(key), error.toString());
                return Mono.just(Optional.empty());
            })
            .doOnNext(value -> putCache(key, value));
    }

    /** 包内可见供测试直接验证离线库与分层逻辑。 */
    Optional<IpRegion> doLocate(String ip) {
        boolean ipv6 = ip.indexOf(':') >= 0;
        if (!ipv6) {
            Optional<IpRegion> offline = locateIpv4Offline(ip);
            if (offline.isPresent()) {
                return offline;
            }
            if (!remoteLookupEnabled()) {
                return Optional.empty();
            }
            Optional<IpRegion> pconline = locatePconline(ip);
            if (pconline.isPresent()) {
                return pconline;
            }
            return locateIpwhoIs(ip);
        }
        if (!remoteLookupEnabled()) {
            return Optional.empty();
        }
        return locateIpwhoIs(ip);
    }

    /**
     * 是否允许把访客 IP 发往第三方在线接口（pconline / ipwho.is）。
     * 默认关闭，仅使用插件内置的离线库；设置页已明确告知隐私影响，
     * 站长可后台开启 ipRegionRemoteLookup，也可用
     * -Dmember.ipRegion.remoteLookup=true 或环境变量 MEMBER_IP_REGION_REMOTE_LOOKUP=true。
     */
    static boolean remoteLookupEnabled() {
        String value = System.getProperty("member.ipRegion.remoteLookup");
        if (value == null || value.isBlank()) {
            value = System.getenv("MEMBER_IP_REGION_REMOTE_LOOKUP");
        }
        if (value != null && !value.isBlank()) {
            return "true".equalsIgnoreCase(value.trim());
        }
        Boolean configured = settingsRemoteLookup;
        return configured != null && configured;
    }

    Optional<IpRegion> locateIpv4Offline(String ip) {
        Searcher searcher = offlineSearcher();
        if (searcher == null) {
            return Optional.empty();
        }
        try {
            String raw = searcher.search(ip);
            return parseXdbRegion(raw);
        } catch (Throwable t) {
            log.debug("ip2region 本地查询异常（{}）: {}", maskIp(ip), t.toString());
            return Optional.empty();
        }
    }

    private Searcher offlineSearcher() {
        if (!offlineInitAttempted) {
            synchronized (this) {
                if (!offlineInitAttempted) {
                    try (var in = IpRegionLocator.class.getResourceAsStream("/ipdb/ip2region.xdb")) {
                        if (in != null) {
                            offlineSearcher = Searcher.newWithBuffer(in.readAllBytes());
                        } else {
                            log.warn("插件包内缺少 /ipdb/ip2region.xdb；"
                                + "未显式开启 member.ipRegion.remoteLookup 时不做在线查询");
                        }
                    } catch (Throwable t) {
                        log.warn("加载离线 IPv4 库失败，改用在线接口兜底: {}", t.toString());
                    }
                    offlineInitAttempted = true;
                }
            }
        }
        return offlineSearcher;
    }

    /** 解析 ip2region 结果「国家|区域|省份|城市|运营商」，0 表示未知字段。 */
    static Optional<IpRegion> parseXdbRegion(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String[] parts = raw.split("\\|", -1);
        String province = parts.length > 2 ? cleanField(parts[2]) : "";
        String city = parts.length > 3 ? cleanField(parts[3]) : "";
        if (province.isEmpty() && city.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new IpRegion(province, city));
    }

    private static String cleanField(String value) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || "0".equals(v) || v.contains("内网") || v.contains("保留")) {
            return "";
        }
        return v;
    }

    /** 国内太平洋 IP 接口：仅用于 IPv4（实测其忽略 IPv6 参数直接返回调用方 IP）。 */
    private Optional<IpRegion> locatePconline(String ip) {
        try {
            String url = "https://whois.pconline.com.cn/ipJson.jsp?ip="
                + URLEncoder.encode(ip, StandardCharsets.UTF_8) + "&json=true";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Mozilla/5.0")
                .timeout(Duration.ofMillis(1600))
                .GET()
                .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            Map<?, ?> json = mapper.readValue(new String(response.body(), GBK), Map.class);
            if (json.get("err") != null && !String.valueOf(json.get("err")).isBlank()) {
                return Optional.empty();
            }
            // 二次校验返回的 ip 与请求 ip 一致，避免接口异常时返回服务端自身 IP
            Object echoIp = json.get("ip");
            if (echoIp != null && !ip.equals(String.valueOf(echoIp).trim())) {
                return Optional.empty();
            }
            String province = cleanField(text(json.get("pro")));
            String city = cleanField(text(json.get("city")));
            return province.isEmpty() && city.isEmpty()
                ? Optional.empty() : Optional.of(new IpRegion(province, city));
        } catch (Throwable t) {
            log.debug("pconline 查询失败（{}）: {}", maskIp(ip), t.toString());
            return Optional.empty();
        }
    }

    /** ipwho.is：HTTPS 支持 IPv6，lang=zh-CN 返回中文省市；带返回 IP 一致性校验。 */
    private Optional<IpRegion> locateIpwhoIs(String ip) {
        try {
            String url = "https://ipwho.is/" + URLEncoder.encode(ip, StandardCharsets.UTF_8) + "?lang=zh-CN";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Mozilla/5.0")
                .timeout(Duration.ofMillis(1800))
                .GET()
                .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            Map<?, ?> json = mapper.readValue(response.body(), Map.class);
            Object success = json.get("success");
            if (!(Boolean.TRUE.equals(success) || "true".equals(String.valueOf(success)))) {
                return Optional.empty();
            }
            Object echoIp = json.get("ip");
            if (echoIp != null && !ip.equalsIgnoreCase(String.valueOf(echoIp).trim())) {
                return Optional.empty();
            }
            String province = cleanField(text(json.get("region")));
            String city = cleanField(text(json.get("city")));
            return province.isEmpty() && city.isEmpty()
                ? Optional.empty() : Optional.of(new IpRegion(province, city));
        } catch (Throwable t) {
            log.debug("ipwho.is 查询失败（{}）: {}", maskIp(ip), t.toString());
            return Optional.empty();
        }
    }

    private void putCache(String key, Optional<IpRegion> value) {
        if (cache.size() >= MAX_CACHE_SIZE) {
            long now = System.currentTimeMillis();
            cache.entrySet().removeIf(e -> e.getValue().expiresAtMillis() <= now);
            if (cache.size() >= MAX_CACHE_SIZE) {
                cache.clear();
            }
        }
        long ttl = value.isPresent() ? SUCCESS_TTL_MS : FAILURE_TTL_MS;
        cache.put(key, new CachedRegion(value, System.currentTimeMillis() + ttl));
    }

    /** 只放行字面量公网 IPv4/IPv6，拒绝内网、回环、链路本地、CGNAT、文档测试段并限制字符集。 */
    static boolean isUsablePublicIp(String ip) {
        if (ip == null) {
            return false;
        }
        String value = ip.trim();
        if (value.length() < 2 || value.length() > 45 || !value.matches("^[0-9a-fA-F:.]+$")) {
            return false;
        }
        if (value.indexOf(':') >= 0) {
            try {
                // 字符集已限制为十六进制/冒号/点，这里只会做字面量解析，不会触发 DNS
                java.net.InetAddress parsed = java.net.InetAddress.getByName("[" + value + "]");
                if (parsed instanceof java.net.Inet6Address) {
                    if (parsed.isAnyLocalAddress() || parsed.isLoopbackAddress()
                        || parsed.isLinkLocalAddress() || parsed.isSiteLocalAddress()
                        || parsed.isMulticastAddress()) {
                        return false;
                    }
                    byte[] b = parsed.getAddress();
                    // fc00::/7 唯一本地地址（ULA）
                    if ((b[0] & 0xfe) == 0xfc) {
                        return false;
                    }
                    // 2001:db8::/32 文档示例段
                    if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01
                        && (b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8) {
                        return false;
                    }
                    return true;
                }
                // ::ffff:a.b.c.d 等会被规范化成 Inet4Address，继续走 IPv4 判断
                value = parsed.getHostAddress();
            } catch (Exception e) {
                return false;
            }
        }
        String[] parts = value.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] nums = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) {
                return false;
            }
            try {
                nums[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (nums[i] < 0 || nums[i] > 255) {
                return false;
            }
        }
        if (nums[0] == 0 || nums[0] == 10 || nums[0] == 127 || nums[0] >= 224) {
            return false;
        }
        if (nums[0] == 169 && nums[1] == 254) {
            return false;
        }
        if (nums[0] == 172 && nums[1] >= 16 && nums[1] <= 31) {
            return false;
        }
        if (nums[0] == 192 && (nums[1] == 168 || (nums[1] == 0 && nums[2] == 2))) {
            return false;
        }
        if (nums[0] == 100 && nums[1] >= 64 && nums[1] <= 127) {
            return false;
        }
        if (nums[0] == 198 && ((nums[1] == 51 && nums[2] == 100) || nums[1] == 18 || nums[1] == 19)) {
            return false;
        }
        return !(nums[0] == 203 && nums[1] == 0 && nums[2] == 113);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
