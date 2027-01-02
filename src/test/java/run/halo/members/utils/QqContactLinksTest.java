package run.halo.members.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.app.extension.Metadata;
import run.halo.members.Member;
import run.halo.members.vo.MemberVo;

class QqContactLinksTest {

    @AfterEach
    void resetSiteBase() {
        QqContactLinks.useSiteBase(null);
        QqContactLinks.setSiteBaseSupplier(null);
    }

    @Test
    @DisplayName("手机与电脑兜底链接分别生成且只用合法 QQ 号，短链基址动态取本站")
    void buildsSeparateMobileAndPcFallbackLinks() {
        QqContactLinks.setSiteBaseSupplier(() -> "https://site.example/q/");
        assertThat(QqContactLinks.mobileUrl(null, "123456789"))
            .isEqualTo("https://site.example/q/123456789")
            .startsWith("https://site.example/q/");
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
    @DisplayName("短链基址只接受 http(s) 绝对地址，相对路径不得污染兜底前缀（HALO-197）")
    void siteBaseMustBeAbsoluteHttp() {
        assertThat(QqContactLinks.isAbsoluteHttpBase("https://site.example/q/")).isTrue();
        assertThat(QqContactLinks.isAbsoluteHttpBase("http://site.example")).isTrue();
        assertThat(QqContactLinks.isAbsoluteHttpBase("/q/")).isFalse();
        assertThat(QqContactLinks.isAbsoluteHttpBase("//site.example/q/")).isFalse();
        assertThat(QqContactLinks.isAbsoluteHttpBase("javascript:alert(1)")).isFalse();
        assertThat(QqContactLinks.isAbsoluteHttpBase("ftp://site.example")).isFalse();

        QqContactLinks.useSiteBase("/q/");
        assertThat(QqContactLinks.MOBILE_FALLBACK_PREFIX).isEmpty();
        assertThat(QqContactLinks.mobileFallbackForQq("123456789")).isEmpty();
        QqContactLinks.useSiteBase("https://site.example/q/");
        assertThat(QqContactLinks.mobileUrl(null, "123456789"))
            .isEqualTo("https://site.example/q/123456789");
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

        QqContactLinks.setSiteBaseSupplier(() -> "https://site.example/q/");
        MemberVo vo = MemberVo.from(member);
        assertThat(vo.getContactUrl()).isEqualTo("https://site.example/q/123456789");
        assertThat(vo.getContactMobileUrl()).isEqualTo(vo.getContactUrl());
        assertThat(vo.getContactPcUrl()).startsWith("tencent://ntqq-open");
        assertThat(vo.getContactFallback()).isTrue();
        assertThat(spec.getQqFriendLink()).isNull();
    }

    @Test
    @DisplayName("未配置本站基址时不生成跨站短链，公开视图与只读 DTO 脱敏")
    void noHardcodedDomainAndRedactedViews() {
        QqContactLinks.useSiteBase(null);
        QqContactLinks.setSiteBaseSupplier(null);
        assertThat(QqContactLinks.MOBILE_FALLBACK_PREFIX).isEmpty();
        assertThat(QqContactLinks.mobileFallbackForQq("123456789")).isEmpty();

        Member member = new Member();
        Metadata metadata = new Metadata();
        metadata.setName("m-privacy");
        member.setMetadata(metadata);
        Member.MemberSpec spec = new Member.MemberSpec();
        spec.setDisplayName("测试");
        spec.setQq("123456789");
        spec.setEmail("123456789@qq.com");
        spec.setAvatar("https://q1.qlogo.cn/g?b=qq&nk=123456789&s=160");
        spec.setQqFriendLink("https://qm.qq.com/q/123456789");
        member.setSpec(spec);
        metadata.setAnnotations(java.util.Map.of(
            "member.plugin.halo.run/claim-token-abc", "secret-digest",
            "custom/arbitrary", "leak"));

        var vo = MemberVo.from(member);
        var pub = vo.publicView();
        // HALO-331：QQ 号按公开设计原样下发，qlogo 头像与兜底加好友链接一并恢复
        assertThat(pub.getSpec().getQq()).isEqualTo("123456789");
        assertThat(pub.getSpec().getEmail()).isNull();
        assertThat(pub.getSpec().getQqFriendLink()).isEqualTo("https://qm.qq.com/q/123456789");
        assertThat(pub.getSpec().getAvatar())
            .isEqualTo("https://q1.qlogo.cn/g?b=qq&nk=123456789&s=160");
        assertThat(pub.getAvatar()).isEqualTo("https://q1.qlogo.cn/g?b=qq&nk=123456789&s=160");
        assertThat(pub.getEmail()).isNull();
        assertThat(pub.getMetadata().getAnnotations()).isEmpty();
        assertThat(String.valueOf(pub.getContactUrl())).contains("123456789");

        var view = vo.redactedForView();
        assertThat(view.getSpec().getQq()).isNull();
        assertThat(view.getSpec().getEmail()).isNull();
        assertThat(view.getSpec().getQqFriendLink()).isNull();
        assertThat(view.getSpec().getAvatar()).isNull();
        assertThat(view.getContactUrl()).isNull();
        assertThat(view.getMetadata().getAnnotations()).isEmpty();
    }
}
