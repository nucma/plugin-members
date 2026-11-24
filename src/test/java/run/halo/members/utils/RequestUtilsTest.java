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
}
