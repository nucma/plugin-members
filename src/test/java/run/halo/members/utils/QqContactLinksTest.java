package run.halo.members.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.app.extension.Metadata;
import run.halo.members.Member;
import run.halo.members.vo.MemberVo;

class QqContactLinksTest {

    @Test
    @DisplayName("手机与电脑兜底链接分别生成且只用合法 QQ 号")
    void buildsSeparateMobileAndPcFallbackLinks() {
        assertThat(QqContactLinks.mobileUrl(null, "123456789"))
            .isEqualTo(QqContactLinks.MOBILE_FALLBACK_PREFIX + "123456789")
            .isEqualTo("https://nucma.cn/q/123456789")
            .startsWith("https://nucma.cn/q/");
        assertThat(QqContactLinks.mobileLaunchTarget("2444900632"))
            .startsWith("https://ti.qq.com/open_qq/index2.html?url=")
            .contains("%26version%3D1.0%26uin%3D2444900632")
            .doesNotContain("source%3D2");
        assertThat(QqContactLinks.mobileLaunchTarget("abc")).isEmpty();
        assertThat(QqContactLinks.pcUrl("", "123456789"))
            .isEqualTo("tencent://ntqq-open?subCmd=profile&action=openMiniBuddyProfile&actionParams=%7B%22uin%22%3A%22123456789%22%2C%22sourceType%22%3A%22QrCodeShareBuddyLink%22%7D");
        assertThat(QqContactLinks.isFallback(null, " 123456789 ")).isTrue();

        // 非法 QQ 不拼链接
        assertThat(QqContactLinks.mobileUrl(null, "1234")).isEmpty();
        assertThat(QqContactLinks.pcUrl(null, "12345678901a")).isEmpty();
        assertThat(QqContactLinks.pcUrl(null, "javascript:alert(1)")).isEmpty();
        assertThat(QqContactLinks.isFallback(null, "")).isFalse();
    }

    @Test
    @DisplayName("qm.qq.com 主链接永远优先，不被兜底覆盖")
    void primaryLinkAlwaysWins() {
        String primary = "https://qm.qq.com/q/AbCd1234";
        assertThat(QqContactLinks.mobileUrl(primary, "123456789")).isEqualTo(primary);
        assertThat(QqContactLinks.pcUrl(primary, "123456789")).isEqualTo(primary);
        assertThat(QqContactLinks.isFallback(primary, "123456789")).isFalse();
    }

    @Test
    @DisplayName("MemberVo 自动带出主链接优先的 contactUrl / contactPcUrl，且不污染 spec")
    void memberVoComputesContactLinksWithoutMutatingSpec() {
        Member member = new Member();
        Metadata metadata = new Metadata();
        metadata.setName("m-test");
        metadata.setCreationTimestamp(Instant.parse("2026-12-26T00:00:00Z"));
        member.setMetadata(metadata);
        Member.MemberSpec spec = new Member.MemberSpec();
        spec.setDisplayName("测试墙");
        spec.setQq("123456789");
        spec.setQqFriendLink(null);
        member.setSpec(spec);

        MemberVo vo = MemberVo.from(member);
        assertThat(vo.getContactUrl()).isEqualTo(QqContactLinks.MOBILE_FALLBACK_PREFIX + "123456789");
        assertThat(vo.getContactMobileUrl()).isEqualTo(vo.getContactUrl());
        assertThat(vo.getContactPcUrl()).startsWith("tencent://ntqq-open");
        assertThat(vo.getContactFallback()).isTrue();
        assertThat(spec.getQqFriendLink()).isNull();
    }
}
