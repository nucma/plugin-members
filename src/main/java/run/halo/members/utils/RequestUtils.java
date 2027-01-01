package run.halo.members.utils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;

import org.springframework.web.reactive.function.server.ServerRequest;

/**
 * HTTP 请求工具类
 * 提取客户端信息的通用方法
 * 
 * @author Sky
 * @since 2.0.0
 */
public class RequestUtils {

    private RequestUtils() {
        // 工具类，禁止实例化
    }

    /**
     * 获取客户端IP地址
     * 支持代理和负载均衡场景
     * 
     * @param request ServerRequest
     * @return 客户端IP地址
     */
    public static String getClientIP(ServerRequest request) {
        InetSocketAddress peer = null;
        try {
            peer = connectionRemoteAddress(request.exchange().getRequest());
        } catch (Throwable ignored) {
            // MockServerRequest 等没有 exchange，回落到 ServerRequest 自带地址。
        }
        if (peer == null) {
            peer = request.remoteAddress().orElse(null);
        }
        return resolveForTest(peer, request.headers()::firstHeader);
    }

    /**
     * 面向 {@code @RestController} 风格的控制器：它们拿到的是底层请求对象。
     *
     * <p>Halo 2.27 的 forward-headers-strategy=native 会把 Spring remoteAddress 改写成
     * XFF 最左值（客户端可伪造），所以这里取 Reactor Netty 的 TCP 层真实对端判断代理是否可信。
     */
    public static String getClientIP(org.springframework.http.server.reactive.ServerHttpRequest request) {
        return resolveForTest(connectionRemoteAddress(request),
            name -> request.getHeaders().getFirst(name));
    }

    private static InetSocketAddress connectionRemoteAddress(
        org.springframework.http.server.reactive.ServerHttpRequest request) {
        // Spring 官方静态解包：递归穿过 mutate/decorator 包装（Halo native 转发头策略会
        // mutate 请求改写 remoteAddress），拿到最底层 Reactor Netty 原生请求。
        // 手写反射拿不到被包装的真实请求，信任边界会错用被改写的 remoteAddress。
        Object nativeRequest = null;
        try {
            nativeRequest = org.springframework.http.server.reactive.ServerHttpRequestDecorator
                .getNativeRequest(request);
        } catch (Throwable ignored) {
            // MockServerHttpRequest 等测试替身不是 Reactor 请求，回落到 Spring 地址。
        }
        if (nativeRequest instanceof reactor.netty.http.server.HttpServerRequest nettyRequest) {
            SocketAddress address = nettyRequest.connectionRemoteAddress();
            if (address instanceof InetSocketAddress inetSocketAddress
                && inetSocketAddress.getAddress() != null) {
                return inetSocketAddress;
            }
        }
        return request.getRemoteAddress();
    }

    static String resolveForTest(InetSocketAddress remoteAddress,
        java.util.function.Function<String, String> firstHeader) {
        if (remoteAddress != null && remoteAddress.getAddress() != null) {
            // 只有来自本机/内网反向代理的请求才读取转发头，避免公网调用方伪造 IP。
            if (isTrustedProxy(remoteAddress)) {
                String forwarded = firstForwardedIp(firstHeader.apply(forwardHeaderName()));
                if (forwarded != null) {
                    return forwarded;
                }
            }
            return remoteAddress.getAddress().getHostAddress();
        }
        return "unknown";
    }

    /** 只信任一个转发头，默认 X-Forwarded-For，可通过 -Dmember.trustedProxyHeader 指定。 */
    private static String forwardHeaderName() {
        String name = System.getProperty("member.trustedProxyHeader");
        if (name == null || name.isBlank()) {
            name = System.getenv("MEMBER_TRUSTED_PROXY_HEADER");
        }
        if (name == null || name.isBlank()) {
            return "X-Forwarded-For";
        }
        String trimmed = name.trim();
        // 防注入非法头名：只接受常见 token 字符
        return trimmed.matches("[A-Za-z0-9-]+") ? trimmed : "X-Forwarded-For";
    }

    /**
     * 仅默认信任本机回环/链路本地反代；私网对端不再一律信任 XFF。
     * 反代在其它固定地址时通过 -Dmember.trustedProxies 或 MEMBER_TRUSTED_PROXIES 显式配置
     * 真实 CIDR（如 10.0.0.0/8、172.16.0.0/12、fd00::/8）或单个 IP。
     */
    private static boolean isTrustedProxy(InetSocketAddress remoteAddress) {
        InetAddress address = remoteAddress.getAddress();
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()
            || address.isLinkLocalAddress()) {
            return true;
        }
        String configured = System.getProperty("member.trustedProxies");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("MEMBER_TRUSTED_PROXIES");
        }
        if (configured == null || configured.isBlank()) {
            return false;
        }
        byte[] remoteBytes = address.getAddress();
        for (var raw : configured.split(",")) {
            if (matchesCidr(remoteBytes, raw.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 真实 CIDR/单 IP 匹配：逐位比较网络前缀，不再用字符串 startsWith 做「伪 CIDR」
     * （例如前缀 10.0.0 会误信 10.0.0.1 之外的 10.0.0.0/16 甚至 100.0.0.x）。
     */
    static boolean matchesCidr(byte[] remoteBytes, String cidr) {
        if (cidr == null || cidr.isBlank()) {
            return false;
        }
        String spec = cidr;
        int prefix = -1;
        int slash = spec.indexOf('/');
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(spec.substring(slash + 1).trim());
            } catch (NumberFormatException e) {
                return false;
            }
            spec = spec.substring(0, slash).trim();
        }
        if (spec.startsWith("[") && spec.endsWith("]")) {
            spec = spec.substring(1, spec.length() - 1);
        }
        InetAddress network;
        try {
            // 配置项来自管理员信任的静态配置，允许解析为字面量
            network = parseTrustedLiteral(spec);
        } catch (Exception e) {
            return false;
        }
        if (network == null) {
            return false;
        }
        byte[] netBytes = network.getAddress();
        if (netBytes.length != remoteBytes.length) {
            return false;
        }
        int maxBits = netBytes.length * 8;
        if (prefix < 0) {
            prefix = maxBits;
        }
        if (prefix > maxBits) {
            return false;
        }
        int fullBytes = prefix / 8;
        int remainingBits = prefix % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (netBytes[i] != remoteBytes[i]) {
                return false;
            }
        }
        if (remainingBits > 0) {
            int mask = 0xFF << (8 - remainingBits) & 0xFF;
            if ((netBytes[fullBytes] & mask) != (remoteBytes[fullBytes] & mask)) {
                return false;
            }
        }
        return true;
    }

    private static InetAddress parseTrustedLiteral(String literal) throws java.net.UnknownHostException {
        // 只接受 IP 字面量，避免触发 DNS
        if (literal.isEmpty() || literal.length() > 64) {
            return null;
        }
        if (literal.indexOf(':') >= 0) {
            for (int i = 0; i < literal.length(); i++) {
                char c = literal.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
                if (!ok) {
                    return null;
                }
            }
            return InetAddress.getByName("[" + literal + "]");
        }
        String normalized = normalizeIpv4(literal);
        if (normalized == null) {
            return null;
        }
        return InetAddress.getByName(normalized);
    }

    private static boolean isUniqueLocalIpv6(InetAddress address) {
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    /**
     * 取转发链里最可信的一跳，并只做字面量解析。
     *
     * <p>取最右值而不是最左值：{@code X-Forwarded-For} 由每一跳代理追加，最左值客户端可以
     * 随意填写，用它做限流 key 等于把限流关掉；最右值是可信代理亲眼看到的对端地址。
     *
     * <p>不做任何 DNS 解析：原实现对 {@code [0-9a-fA-F:]+} 的输入直接调用
     * {@code InetAddress.getByName}，像 {@code X-Forwarded-For: beef} 这种既不是 IP 又长得像
     * 十六进制的值会进入域名解析；本方法在 Netty 事件循环上同步执行，几十个并发就足以把
     * 全站接口拖住。
     */
    private static String firstForwardedIp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String[] hops = value.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String normalized = normalizeLiteral(hops[i].trim());
            if (normalized != null) {
                return normalized;
            }
        }
        return null;
    }

    /**
     * 只接受 IPv4/IPv6 字面量，返回规范化后的文本（仅用于限流 key，不发起网络查询）。
     *
     * @return 规范化地址；不是 IP 字面量时返回 {@code null}
     */
    private static String normalizeLiteral(String candidate) {
        if (candidate.isEmpty() || candidate.length() > 45) {
            return null;
        }
        String value = candidate;
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.indexOf(':') < 0) {
            return normalizeIpv4(value);
        }
        // IPv6：只保留十六进制与分隔符的结构，统一小写，避免同一地址多种写法被当成不同 key
        if (value.contains("%") || value.contains(":::")) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
            if (!allowed) {
                return null;
            }
        }
        if (value.indexOf(':') < 2) {
            return null;
        }
        // 真正解析并按规范形式归一 IPv6，防同一地址多种写法绕过限流
        try {
            InetAddress parsed = InetAddress.getByName("[" + value + "]");
            if (!(parsed instanceof java.net.Inet6Address)) {
                return null;
            }
            return parsed.getHostAddress().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        StringBuilder builder = new StringBuilder(15);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                if (part.charAt(j) < '0' || part.charAt(j) > '9') {
                    return null;
                }
            }
            int octet = Integer.parseInt(part);
            if (octet > 255) {
                return null;
            }
            if (i > 0) {
                builder.append('.');
            }
            builder.append(octet);
        }
        return builder.toString();
    }

    /**
     * 获取User-Agent
     * 
     * @param request ServerRequest
     * @return User-Agent字符串
     */
    public static String getUserAgent(ServerRequest request) {
        return request.headers().firstHeader("User-Agent");
    }

    /**
     * 获取Referer
     * 
     * @param request ServerRequest
     * @return Referer字符串
     */
    public static String getReferer(ServerRequest request) {
        return request.headers().firstHeader("Referer");
    }
}
