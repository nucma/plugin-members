package run.halo.members.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import run.halo.members.service.SettingConfigMember.AffinityGroupConfig;
import run.halo.members.service.SettingConfigMember.BasicGroupConfig;
import run.halo.members.service.SettingConfigMember.ClaimGroupConfig;
import run.halo.members.service.SettingConfigMember.NotificationGroupConfig;
import run.halo.members.service.SettingConfigMember.VerificationGroupConfig;

class SettingConfigMemberImplTest {

    @Test
    @DisplayName("客服邮箱按 notification 组读取，老配置回退 basic")
    void supportEmailIsReadFromNotificationGroup() {
        var notification = new NotificationGroupConfig();
        notification.setSupportEmail("support@nucma.cn");

        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(),
            Optional.of(notification), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty());

        assertEquals("support@nucma.cn", config.getSupportEmail(),
            "设置页把 supportEmail 写在 notification 组，读取端必须同组");
    }

    @Test
    @DisplayName("新验证策略组的值优先生效")
    void verificationGroupWins() {
        var verification = new VerificationGroupConfig();
        verification.setApplyEmailRequired(false);
        verification.setApplySendCaptcha(false);
        verification.setClaimEmailRequired(false);
        verification.setClaimSendCaptcha(false);
        verification.setWithdrawEmailRequired(false);
        verification.setWithdrawSendCaptcha(false);

        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(verification), Optional.empty());

        assertFalse(config.isApplyEmailRequired());
        assertFalse(config.isApplySendCaptcha());
        assertFalse(config.isClaimEmailRequired());
        assertFalse(config.isClaimSendCaptcha());
        assertFalse(config.isWithdrawEmailRequired());
        assertFalse(config.isWithdrawSendCaptcha());
    }

    @Test
    @DisplayName("老站点没有验证策略组时三条流程默认全开")
    void verificationDefaultsWhenGroupMissing() {
        var claim = new ClaimGroupConfig();
        claim.setClaimSendCaptcha(false);

        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.of(claim), Optional.empty(),
            Optional.empty(), Optional.empty());

        assertTrue(config.isApplyEmailRequired());
        assertTrue(config.isApplySendCaptcha());
        assertTrue(config.isClaimEmailRequired());
        assertFalse(config.isClaimSendCaptcha(), "认领图码仍读老 claim 组，升级零丢失");
        assertTrue(config.isWithdrawEmailRequired());
        assertTrue(config.isWithdrawSendCaptcha());
    }

    @Test
    @DisplayName("关系增量设置缺省为开、3 分钟、03:30")
    void affinityIncrementalDefaults() {
        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty());

        assertTrue(config.isAffinityIncrementalEnabled());
        assertEquals(3, config.effectiveIncrementalDelayMinutes());
        assertEquals(3, config.effectiveRetryHour());
        assertEquals(30, config.effectiveRetryMinute());
    }

    @Test
    @DisplayName("关系增量设置已保存的值原样保留")
    void affinityIncrementalKeepsSavedValues() {
        var affinity = new AffinityGroupConfig();
        affinity.setAffinityIncrementalEnabled(false);
        affinity.setAffinityIncrementalDelayMinutes(7);
        affinity.setAffinityRetryHour(5);
        affinity.setAffinityRetryMinute(45);

        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.of(affinity), Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty());

        assertFalse(config.isAffinityIncrementalEnabled());
        assertEquals(7, config.effectiveIncrementalDelayMinutes());
        assertEquals(5, config.effectiveRetryHour());
        assertEquals(45, config.effectiveRetryMinute());
    }
}
