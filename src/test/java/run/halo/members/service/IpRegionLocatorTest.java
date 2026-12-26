package run.halo.members.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IpRegionLocatorTest {

    private final IpRegionLocator locator = new IpRegionLocator();

    @Test
    @DisplayName("私网、回环、CGNAT、文档段与非法字符串均不视为公网 IP，公网 IPv4/IPv6 放行")
    void rejectsNonPublicOrMalformedIps() {
        for (String ip : new String[]{
            null, "", "unknown", "127.0.0.1", "10.1.2.3", "192.168.1.10",
            "172.16.0.1", "172.31.255.255", "169.254.1.1", "100.64.0.1",
            "192.0.2.1", "198.51.100.5", "203.0.113.9", "::1", "fe80::1",
            "2001:db8::1", "2001:db8::", "113.207.64.1/../../admin", "0.1.2.3", "256.1.1.1"
        }) {
            assertFalse(IpRegionLocator.isUsablePublicIp(ip), "should reject: " + ip);
        }
        assertTrue(IpRegionLocator.isUsablePublicIp("113.207.64.1"));
        assertTrue(IpRegionLocator.isUsablePublicIp("172.15.1.1"));
        assertTrue(IpRegionLocator.isUsablePublicIp("2400:3200::1"));
    }

    @Test
    @DisplayName("内置离线 ip2region 库对国内 IPv4 本地直接识别省市，无需外网")
    void offlineIpv4DatabaseLocatesDomesticIps() {
        Optional<IpRegionLocator.IpRegion> cq = locator.locateIpv4Offline("113.207.64.1");
        assertTrue(cq.isPresent(), "离线库应命中重庆联通 IP");
        assertTrue((cq.get().province() + cq.get().city()).contains("重庆"), "实际结果: " + cq);

        Optional<IpRegionLocator.IpRegion> bj = locator.locateIpv4Offline("114.114.114.114");
        assertTrue(bj.isPresent(), "离线库应命中 114DNS IP");
        assertTrue((bj.get().province() + bj.get().city()).contains("江苏") || (bj.get().province() + bj.get().city()).contains("南京"), "实际结果: " + bj);
    }

    @Test
    @DisplayName("xdb 结果解析：去掉 0 与内网保留标记")
    void parsesXdbRegionString() {
        var r1 = IpRegionLocator.parseXdbRegion("中国|0|重庆市|重庆市|联通");
        assertEquals("重庆市", r1.orElseThrow().province());
        assertEquals("重庆市", r1.orElseThrow().city());

        var r2 = IpRegionLocator.parseXdbRegion("中国|0|四川省|0|电信");
        assertEquals("四川省", r2.orElseThrow().province());
        assertEquals("", r2.orElseThrow().city());

        assertEquals(Optional.empty(), IpRegionLocator.parseXdbRegion("中国|0|0|0|0"));
        assertEquals(Optional.empty(), IpRegionLocator.parseXdbRegion("内网IP|0|内网IP|内网IP|0"));
    }

    @Test
    @DisplayName("私网 IPv4 与 IPv6 直接返回空，不发起外部请求")
    void locateReturnsEmptyForPrivateIp() {
        assertEquals(Optional.empty(), locator.locate("127.0.0.1").block());
        assertEquals(Optional.empty(), locator.locate("192.168.1.5").block());
        assertEquals(Optional.empty(), locator.locate("fe80::1").block());
    }
}
