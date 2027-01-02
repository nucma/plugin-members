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
    @DisplayName("密码长度限 4–24 位且区分大小写，空配置关闭功能")
    void passwordRules() {
        assertThat(OfficialApplyBypass.matchesPassword("", "Nucma2026")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword(null, "Nucma2026")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("abc", "abc")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("a".repeat(25), "a".repeat(25))).isFalse();

        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026", "Nucma2026")).isTrue();
        assertThat(OfficialApplyBypass.matchesPassword("Nucma2026", "nucma2026")).isFalse();
        assertThat(OfficialApplyBypass.matchesPassword("AbCd", "abcd")).isFalse();
    }

    @Test
    @DisplayName("公开前缀只给前两位：合法 4-24 位密码才返回，区分大小写")
    void prefixOfReturnsOnlyFirstTwoChars() {
        assertThat(OfficialApplyBypass.prefixOf(null)).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("")).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("abc")).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("a".repeat(25))).isEmpty();
        assertThat(OfficialApplyBypass.prefixOf("Nucma2026")).isEqualTo("Nu");
        assertThat(OfficialApplyBypass.prefixOf("  Nucma2026  ")).isEqualTo("Nu");
        assertThat(OfficialApplyBypass.prefixOf("AbCd")).isEqualTo("Ab");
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
