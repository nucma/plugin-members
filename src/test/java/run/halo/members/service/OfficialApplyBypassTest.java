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
    @DisplayName("密码长度限 12–128 位且区分大小写，短口令与空配置关闭功能")
    void passwordRules() {
        assertThat(OfficialApplyBypass.matchesPassword("", "Nucma2026Secure")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(null, "Nucma2026Secure")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("abc", "abc")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026", "Nucma2026")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("a".repeat(129), "a".repeat(129))).isFalse();

        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026Secure", "Nucma2026Secure")).isTrue();
        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026Secure", "nucma2026secure")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("AbCdEfGhIjKl", "abcdefghijkl")).isFalse();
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
    @DisplayName("连续失败触发单 IP 与全局锁定")
    void repeatedFailuresLockOut() {
        String configured = "Nucma2026Secure";
        // 图形验证码长短的正常输入不计入密码失败：连输 20 次短输入也不能锁住直通密码
        for (int i = 0; i < 20; i++) {
            assertThat(OfficialApplyBypass.matchesPassword(configured, "ABCD" + i, "9.9.9.9")).isFalse();
        }
        assertThat(OfficialApplyBypass.matchesPassword(configured, configured, "9.9.9.9")).isTrue();
        for (int i = 0; i < 5; i++) {
            assertThat(OfficialApplyBypass.matchesPassword(configured, "wrong-password-" + i, "1.2.3.4")).isFalse();
        }
        assertThat(OfficialApplyBypass.matchesPassword(configured, configured, "1.2.3.4")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(configured, configured, "5.6.7.8")).isTrue();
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
