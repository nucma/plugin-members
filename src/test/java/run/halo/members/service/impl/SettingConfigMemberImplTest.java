package run.halo.members.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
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
            Optional.empty(), Optional.empty());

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
            Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(verification), Optional.empty());

        assertFalse(config.isApplyEmailRequired());
        assertFalse(config.isApplySendCaptcha());
        assertFalse(config.isClaimEmailRequired());
        assertFalse(config.isClaimSendCaptcha());
        assertFalse(config.isWithdrawEmailRequired());
        assertFalse(config.isWithdrawSendCaptcha());
    }

    @Test
    @DisplayName("verification 组的图形码总开关优先于老 security/basic（HALO-248）")
    void verificationSubmitCaptchaSwitchWins() {
        var basic = new BasicGroupConfig();
        basic.setEnableSubmitCaptcha(true);
        var verification = new VerificationGroupConfig();
        verification.setEnableSubmitCaptcha(false);

        var merged = SettingConfigMemberImpl.merge(basic, Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(verification), Optional.empty());
        assertFalse(merged.isEnableSubmitCaptcha());

        verification.setEnableSubmitCaptcha(true);
        basic.setEnableSubmitCaptcha(false);
        var mergedOn = SettingConfigMemberImpl.merge(basic, Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(verification), Optional.empty());
        assertTrue(mergedOn.isEnableSubmitCaptcha());

        // 老站升级：verification 组存在但缺 enableSubmitCaptcha 键时回退旧值，不悄悄重开（HALO-221/248）
        var upgraded = new VerificationGroupConfig();
        upgraded.setApplyEmailRequired(false);
        basic.setEnableSubmitCaptcha(false);
        var mergedLegacy = SettingConfigMemberImpl.merge(basic, Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(upgraded), Optional.empty());
        assertFalse(mergedLegacy.isEnableSubmitCaptcha());
        assertFalse(mergedLegacy.isApplySendCaptcha());
    }

    @Test
    @DisplayName("老站点没有验证策略组时三条流程默认全开")
    void verificationDefaultsWhenGroupMissing() {
        var claim = new ClaimGroupConfig();
        claim.setClaimSendCaptcha(false);

        var config = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.of(claim), Optional.empty(), Optional.empty(),
            Optional.empty());

        assertTrue(config.isApplyEmailRequired());
        assertTrue(config.isApplySendCaptcha());
        assertTrue(config.isClaimEmailRequired());
        assertFalse(config.isClaimSendCaptcha(), "认领图码仍读老 claim 组，升级零丢失");
        assertTrue(config.isWithdrawEmailRequired());
        assertTrue(config.isWithdrawSendCaptcha());
    }

    @Test
    @DisplayName("前置分组与 IP 归属地开关从 display 组读取，缺省默认开启")
    void displayGroupPinnedAndIpRegionConfig() {
        var display = new run.halo.members.service.SettingConfigMember.DisplayGroupConfig();
        display.setPinnedGroupNames("核心成员, 官方成员\n重庆地区");
        display.setIpRegionGroupFirst(false);
        var merged = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.of(display), Optional.empty(), Optional.empty());
        assertEquals(java.util.List.of("核心成员", "官方成员", "重庆地区"), merged.effectivePinnedGroupList());
        assertFalse(merged.effectiveIpRegionGroupFirst());

        var defaults = SettingConfigMemberImpl.merge(new BasicGroupConfig(), Optional.empty(),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        assertTrue(defaults.effectiveIpRegionGroupFirst());
        assertTrue(defaults.effectivePinnedGroupList().isEmpty());
    }

    @Test
    @DisplayName("启动/读取时 scrub 普通 Setting 中的明文与弱摘要直通口令（HALO-048）")
    void scrubsLegacyPlaintextBypassCode() {
        var cm = new ConfigMap();
        var meta = new run.halo.app.extension.Metadata();
        meta.setName("plugin-members-settings");
        cm.setMetadata(meta);
        cm.setData(Map.of("verification", "{\"officialApplyCode\":\"PlaintextSecret123\"}"));
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        org.mockito.Mockito.when(client.fetch(ConfigMap.class, "plugin-members-settings"))
            .thenReturn(Mono.just(cm));
        org.mockito.Mockito.when(client.update(org.mockito.ArgumentMatchers.any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var impl = new SettingConfigMemberImpl(
            org.mockito.Mockito.mock(ReactiveSettingFetcher.class), client);

        assertTrue(impl.scrubLegacyBypassCode().block());
        assertEquals("{\"officialApplyCode\":\"\"}", cm.getData().get("verification"));
    }
}
