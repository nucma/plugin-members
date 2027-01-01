package run.halo.members.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;

class RequestUtilsTest {

    @Test
    void ignoresForwardedHeadersFromPublicClients() {
        var request = MockServerRequest.builder()
            .remoteAddress(new InetSocketAddress("198.51.100.10", 8080))
            .header("X-Forwarded-For", "203.0.113.8")
            .build();

        assertThat(RequestUtils.getClientIP(request)).isEqualTo("198.51.100.10");
    }

    @Test
    void ignoresForwardedHeadersWhenTcpPeerIsPublicEvenIfHaloRemappedRemoteAddress() {
        // Halo native 会把 Spring remoteAddress 改写成 XFF 最左值；伪造 127.0.0.1 曾让
        // isTrustedProxy 误判。真实 TCP 对端是公网时，XFF 一律不参与 key。
        assertThat(RequestUtils.resolveForTest(
            new InetSocketAddress("198.51.100.10", 8080),
            name -> "127.0.0.1, 203.0.113.8")).isEqualTo("198.51.100.10");
        assertThat(RequestUtils.resolveForTest(
            new InetSocketAddress("127.0.0.1", 8080),
            name -> "127.0.0.1, 203.0.113.8")).isEqualTo("203.0.113.8");
    }

    @Test
    void acceptsForwardedHeadersFromLocalProxy() {
        var request = MockServerRequest.builder()
            .remoteAddress(new InetSocketAddress("127.0.0.1", 8080))
            .header("X-Forwarded-For", "203.0.113.8")
            .build();

        assertThat(RequestUtils.getClientIP(request)).isEqualTo("203.0.113.8");
    }

    @Test
    void linkLocalIsNotImplicitlyTrusted() {
        assertThat(RequestUtils.resolveForTest(
            new InetSocketAddress("169.254.1.1", 8080),
            name -> "203.0.113.8")).isEqualTo("169.254.1.1");
    }

    @Test
    void supportsExplicitCidrsLegacyPrefixesAndIpv6Normalization() {
        try {
            RequestUtils.setConfiguredTrustedProxies("10.0., fd00::/8");
            // 旧 10.0. 前缀按 10.0.0.0/16 兼容解析，仍不误信 10.1.x.x
            assertThat(RequestUtils.resolveForTest(
                new InetSocketAddress("10.0.12.3", 8080),
                name -> "203.0.113.8")).isEqualTo("203.0.113.8");
            assertThat(RequestUtils.resolveForTest(
                new InetSocketAddress("10.1.12.3", 8080),
                name -> "203.0.113.8")).isEqualTo("10.1.12.3");
            // 同一 IPv6 不同写法归一化成同一限流键
            String expanded = RequestUtils.resolveForTest(
                new InetSocketAddress("fd00::1", 8080),
                name -> "2001:0db8:0000:0000:0000:0000:0000:0001");
            String compressed = RequestUtils.resolveForTest(
                new InetSocketAddress("fd00::1", 8080),
                name -> "2001:DB8::1");
            assertThat(expanded).isEqualTo(compressed).startsWith("2001:");
        } finally {
            RequestUtils.setConfiguredTrustedProxies("");
        }
    }

    @Test
    void normalizesIpv4MappedIpv6AtOffsetTenAndEleven() throws Exception {
        byte[] mapped = RequestUtils.normalizedBytes(
            java.net.InetAddress.getByName("::ffff:192.0.2.7"));
        assertThat(mapped).containsExactly((byte) 192, (byte) 0, (byte) 2, (byte) 7);

        byte[] plainV4 = RequestUtils.normalizedBytes(
            java.net.InetAddress.getByName("192.0.2.7"));
        assertThat(plainV4).isEqualTo(mapped);

        byte[] plainV6 = RequestUtils.normalizedBytes(
            java.net.InetAddress.getByName("2001:db8::1"));
        assertThat(plainV6).hasSize(16);

        // 前 10 字节非全零时即便 [10]/[11] 为 0xff 也不能误判为 mapped IPv4
        byte[] malformed = new byte[16];
        malformed[0] = 1;
        malformed[10] = (byte) 0xff;
        malformed[11] = (byte) 0xff;
        malformed[15] = 7;
        assertThat(RequestUtils.normalizedBytes(
            java.net.InetAddress.getByAddress(malformed))).hasSize(16);
    }

    @Test
    void reportsInvalidTrustedProxyEntriesExplicitly() {
        assertThat(RequestUtils.invalidTrustedProxyEntries("10.0.0.0/8, fd00::/8, 10.0."))
            .isEmpty();
        assertThat(RequestUtils.invalidTrustedProxyEntries(
            "10.0.0.0/8, 10.0.0.0/99, 999.1.1.1, example.com"))
            .containsExactly("10.0.0.0/99", "999.1.1.1", "example.com");
    }
}
