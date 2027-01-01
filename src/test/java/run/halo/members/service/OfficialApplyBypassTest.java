package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OfficialApplyBypassTest {

    @BeforeEach
    void clean() {
        OfficialApplyBypass.clearTicketsForTest();
    }

    @Test
    @DisplayName("只接受 pbkdf2:120000 带盐慢哈希，明文与弱摘要一律拒绝（HALO-048）")
    void passwordRules() {
        String plain = "Nucma2026Secure";
        String digest = OfficialApplyBypass.hashPassword(plain);
        assertThat(OfficialApplyBypass.matchesPassword("", plain)).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(null, plain)).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("abc", "abc")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026", "Nucma2026")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("a".repeat(129), "a".repeat(129))).isFalse();

        // 明文配置被拒，不再自动转哈希缓存
        assertThat(OfficialApplyBypass.matchesPassword(plain, plain)).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(digest, plain)).isTrue();
        assertThat(OfficialApplyBypass.matchesPassword(digest, "nucma2026secure")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(digest, "wrong-password-1")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("sha256:" + "a".repeat(64), plain)).isFalse();
        // 低于生成轮次的弱摘要被拒
        String weak = digest.replaceFirst("pbkdf2:120000:", "pbkdf2:10000:");
        assertThat(OfficialApplyBypass.isSlowHash(weak)).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(weak, plain)).isFalse();
    }

    @Test
    @DisplayName("公开前缀永不下发任何密码片段")
    void prefixNeverLeaks() {
        assertThat(OfficialApplyBypass.prefixOf(null)).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("")).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("Nucma2026")).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("Nucma2026Secure")).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("  Nucma2026Secure  ")).isEmpty();
    }

    @Test
    @DisplayName("连续失败只锁定对应来源 IP，空 IP 独立锁定，不误锁其他 IP（HALO-151）")
    void repeatedFailuresLockOut() {
        String digest = OfficialApplyBypass.hashPassword("Nucma2026Secure");
        // 图形验证码长短的正常输入不计入密码失败：连输 20 次短输入也不能锁住直通密码
        for (int i = 0; i < 20; i++) {
            assertThat(OfficialApplyBypass.matchesPassword(digest, "ABCD" + i, "9.9.9.9")).isFalse();
        }
        assertThat(OfficialApplyBypass.matchesPassword(digest, "Nucma2026Secure", "9.9.9.9")).isTrue();
        for (int i = 0; i < 5; i++) {
            assertThat(OfficialApplyBypass.matchesPassword(digest, "wrong-password-" + i, "1.2.3.4")).isFalse();
        }
        assertThat(OfficialApplyBypass.matchesPassword(digest, "Nucma2026Secure", "1.2.3.4")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(digest, "Nucma2026Secure", "5.6.7.8")).isTrue();

        // 空 IP 走 no-ip 独立窗口，仍会锁定
        for (int i = 0; i < 5; i++) {
            assertThat(OfficialApplyBypass.matchesPassword(digest, "wrong-password-" + i, "")).isFalse();
        }
        assertThat(OfficialApplyBypass.matchesPassword(digest, "Nucma2026Secure", "")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(digest, "Nucma2026Secure", "5.6.7.8")).isTrue();
    }

    @Test
    @DisplayName("pbkdf2 带盐慢哈希生效、审计可导出且扩容至千条（HALO-048/301）")
    void slowHashAndAuditSink() {
        String plain = "Nucma2026Secure";
        String digest = OfficialApplyBypass.hashPassword(plain);
        assertThat(digest).startsWith("pbkdf2:");
        assertThat(OfficialApplyBypass.isSlowHash(digest)).isTrue();
        assertThat(OfficialApplyBypass.hashPassword(plain)).isNotEqualTo(digest);
        assertThat(OfficialApplyBypass.matchesPassword(digest, plain, "7.7.7.7")).isTrue();

        var events = new java.util.ArrayList<String>();
        OfficialApplyBypass.setAuditSink(events::add);
        try {
            assertThat(OfficialApplyBypass.matchesPassword(plain, plain, "7.7.7.7")).isFalse();
            assertThat(OfficialApplyBypass.matchesPassword("sha256:" + "a".repeat(64),
                plain, "7.7.7.7")).isFalse();
            for (int i = 0; i < 350; i++) {
                OfficialApplyBypass.matchesPassword("", plain, "8.8." + (i / 250) + "." + (i % 250));
            }
        } finally {
            OfficialApplyBypass.setAuditSink(null);
        }
        assertThat(events).anyMatch(event -> event.contains("CONFIG_REJECTED"));
        assertThat(OfficialApplyBypass.recentAuditEvents()).hasSizeLessThanOrEqualTo(1000);
        assertThat(OfficialApplyBypass.recentAuditEvents().size()).isGreaterThan(200);
        assertThat(events).noneMatch(event -> event.contains(plain));
    }

    @Test
    @DisplayName("票据绑定 QQ、一次性消费、不可跨 QQ 冒用")
    void ticketIsSingleUseAndBoundToQq() {
        String ticket = OfficialApplyBypass.issueTicket("123456789");
        assertThat(OfficialApplyBypass.consumeTicket(ticket, "111111111")).isFalse();

        String ticket2 = OfficialApplyBypass.issueTicket("123456789");
        assertThat(OfficialApplyBypass.consumeTicket(ticket2, "123456789")).isTrue();
        // 第二次重放同一票据必须失败
        assertThat(OfficialApplyBypass.consumeTicket(ticket2, "123456789")).isFalse();
        assertThat(OfficialApplyBypass.consumeTicket("random-forged-token", "123456789")).isFalse();
    }
}
