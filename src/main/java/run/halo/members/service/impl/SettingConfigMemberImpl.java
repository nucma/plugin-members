package run.halo.members.service.impl;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import run.halo.members.service.OfficialApplyBypass;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.service.SettingConfigMember.BasicGroupConfig;
import run.halo.members.service.SettingConfigMember.ClaimGroupConfig;
import run.halo.members.service.SettingConfigMember.DisplayGroupConfig;
import run.halo.members.service.SettingConfigMember.NotificationGroupConfig;
import run.halo.members.service.SettingConfigMember.SecurityGroupConfig;
import run.halo.members.service.SettingConfigMember.StudentCountGroupConfig;
import run.halo.members.service.SettingConfigMember.VerificationGroupConfig;

/**
 * 成员管理插件配置服务实现
 * @since 1.0.34
 */
@Component
@RequiredArgsConstructor
public class SettingConfigMemberImpl implements SettingConfigMember {

    private static final Logger log = LoggerFactory.getLogger(SettingConfigMemberImpl.class);
    private static final String SETTING_NAME = "plugin-members-settings";
    private static final String OFFICIAL_CODE_KEY = "officialApplyCode";

    private final ReactiveSettingFetcher settingFetcher;
    private final ReactiveExtensionClient client;

    @PostConstruct
    void scrubOnStartup() {
        scrubLegacyBypassCode()
            .doOnError(error -> log.warn("[AUDIT][OFFICIAL-BYPASS] 启动清理历史明文口令失败: {}",
                error.toString()))
            .subscribe();
    }

    @Override
    public Mono<BasicConfig> getBasicConfig() {
        return Mono.zip(
                settingFetcher.fetch(BasicGroupConfig.GROUP, BasicGroupConfig.class)
                    .defaultIfEmpty(new BasicGroupConfig()),
                optionalGroup(NotificationGroupConfig.GROUP, NotificationGroupConfig.class),
                optionalGroup(SecurityGroupConfig.GROUP, SecurityGroupConfig.class),
                optionalGroup(ClaimGroupConfig.GROUP, ClaimGroupConfig.class),
                optionalGroup(DisplayGroupConfig.GROUP, DisplayGroupConfig.class),
                optionalGroup(VerificationGroupConfig.GROUP, VerificationGroupConfig.class),
                optionalGroup(StudentCountGroupConfig.GROUP, StudentCountGroupConfig.class)
            )
            .map(tuple -> merge(tuple.getT1(), tuple.getT2(), tuple.getT3(), tuple.getT4(),
                tuple.getT5(), tuple.getT6(), tuple.getT7()))
            .flatMap(config -> {
                String code = config.getOfficialApplyCode();
                if (StringUtils.isBlank(code) || OfficialApplyBypass.isSlowHash(code)) {
                    return Mono.just(config);
                }
                // 直调设置 API 写入明文/弱摘要时每次读取都会清除，不留明文（HALO-048）
                return scrubLegacyBypassCode().thenReturn(config);
            });
    }

    /**
     * 启动与读取时 scrub 历史明文 / sha256: / 弱轮次 pbkdf2: 直通口令，
     * 普通 Setting 中只允许保留符合 120000 轮要求的 pbkdf2 慢哈希（HALO-048）。
     */
    Mono<Boolean> scrubLegacyBypassCode() {
        return client.fetch(ConfigMap.class, SETTING_NAME)
            .flatMap(cm -> {
                var data = cm.getData();
                if (data == null || data.isEmpty()) {
                    return Mono.just(false);
                }
                boolean changed = false;
                var patched = new HashMap<String, String>();
                for (var entry : data.entrySet()) {
                    String value = entry.getValue();
                    if (value != null && value.contains(OFFICIAL_CODE_KEY)) {
                        try {
                            JsonNode node = MAPPER.readTree(value);
                            if (node instanceof ObjectNode object
                                && object.has(OFFICIAL_CODE_KEY)) {
                                String code = object.get(OFFICIAL_CODE_KEY).asText("");
                                if (!StringUtils.isBlank(code)
                                    && !OfficialApplyBypass.isSlowHash(code)) {
                                    object.put(OFFICIAL_CODE_KEY, "");
                                    value = MAPPER.writeValueAsString(object);
                                    changed = true;
                                }
                            }
                        } catch (Exception ignored) {
                            // 非 JSON 组字符串不处理，避免破坏其它设置
                        }
                    }
                    patched.put(entry.getKey(), value);
                }
                if (!changed) {
                    return Mono.just(false);
                }
                log.warn("[AUDIT][OFFICIAL-BYPASS] 已 scrub 普通 Setting 中的非 pbkdf2 直通口令明文/弱摘要");
                cm.setData(patched);
                return client.update(cm).thenReturn(true);
            })
            .defaultIfEmpty(false)
            .timeout(Duration.ofSeconds(10))
            .onErrorResume(error -> {
                log.warn("[AUDIT][OFFICIAL-BYPASS] scrub 非 pbkdf2 直通口令失败: {}",
                    error.toString());
                return Mono.just(false);
            });
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private <T> Mono<Optional<T>> optionalGroup(String group, Class<T> type) {
        return settingFetcher.fetch(group, type)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
    }

    /** 包内可见供配置迁移回归测试直接调用；生产只从 {@link #getBasicConfig()} 进来。 */
    static BasicConfig merge(BasicGroupConfig basic,
                              Optional<NotificationGroupConfig> notification,
                              Optional<SecurityGroupConfig> security,
                              Optional<ClaimGroupConfig> claim,
                              Optional<DisplayGroupConfig> display,
                              Optional<VerificationGroupConfig> verification,
                              Optional<StudentCountGroupConfig> studentCount) {
        var config = new BasicConfig();
        config.setAutoApprove(basic.isAutoApprove());
        config.setAutoApproveWithdraw(basic.isAutoApproveWithdraw());
        config.setPendingCapacity(basic.getPendingCapacity());
        config.setDefaultGroupName(basic.getDefaultGroupName());
        config.setForbidSelectedGroupName(basic.getForbidSelectedGroupName());

        var notificationConfig = notification.orElse(null);
        config.setEnableAdminNotification(notificationConfig == null
            || notificationConfig.isEnableAdminNotification());
        config.setAdminUsername(notificationConfig != null
            ? notificationConfig.getAdminUsername() : "admin");
        config.setSendEmail(notificationConfig != null
            ? notificationConfig.isSendEmail() : basic.isSendEmail());
        config.setAdminEmail(notificationConfig != null
            ? notificationConfig.getAdminEmail() : basic.getAdminEmail());
        // supportEmail 的设置项在 notification 组，必须从这里读；老配置没有这个键时留空。
        config.setSupportEmail(notificationConfig != null
            ? notificationConfig.getSupportEmail() : "");
        config.setMailBrandLogoUrl(notificationConfig == null
            ? "" : StringUtils.defaultString(notificationConfig.getMailBrandLogoUrl()));
        config.setMailBrandName(notificationConfig == null
            ? "" : StringUtils.defaultString(notificationConfig.getMailBrandName()));
        config.setMailBrandDomain(notificationConfig == null
            ? "" : StringUtils.defaultString(notificationConfig.getMailBrandDomain()));

        var securityConfig = security.orElse(null);
        config.setEnableRateLimit(securityConfig != null
            ? securityConfig.isEnableRateLimit() : basic.isEnableRateLimit());
        config.setMaxRequestsPerMinute(securityConfig != null
            ? securityConfig.getMaxRequestsPerMinute() : basic.getMaxRequestsPerMinute());
        config.setEnableSubmitCaptcha(securityConfig != null
            ? securityConfig.isEnableSubmitCaptcha() : basic.isEnableSubmitCaptcha());
        config.setEnableSecurityBlocklist(securityConfig != null
            ? securityConfig.isEnableSecurityBlocklist() : basic.isEnableSecurityBlocklist());
        config.setBlockedIpList(securityConfig != null
            ? securityConfig.getBlockedIpList() : basic.getBlockedIpList());
        config.setBlockedUserAgentKeywords(securityConfig != null
            ? securityConfig.getBlockedUserAgentKeywords() : basic.getBlockedUserAgentKeywords());
        config.setRejectMissingUserAgent(securityConfig != null
            ? securityConfig.isRejectMissingUserAgent() : basic.isRejectMissingUserAgent());
        config.setTrustedProxyCidrs(StringUtils.defaultString(securityConfig != null
            ? securityConfig.getTrustedProxyCidrs() : basic.getTrustedProxyCidrs()));
        config.setIpRegionRemoteLookup(securityConfig != null
            ? securityConfig.isIpRegionRemoteLookup() : basic.isIpRegionRemoteLookup());
        // 认领专用配置：优先读 claim 组，缺失时回退旧位置（basic），保证升级无损
        var claimConfig = claim.orElse(null);
        config.setAutoApproveClaim(claimConfig != null
            ? claimConfig.isAutoApproveClaim() : basic.isAutoApproveClaim());
        // 验证策略：新组优先；老站点没有新组时按「现状全开」回退，配置零丢失。
        var verificationConfig = verification.orElse(null);
        // 图形码总开关已在 verification 组展示：必须优先读新组，否则后台关闭开关实际无效（HALO-221/248）
        boolean submitCaptchaEnabled = verificationConfig != null
            && verificationConfig.getEnableSubmitCaptcha() != null
            ? verificationConfig.getEnableSubmitCaptcha()
            : config.isEnableSubmitCaptcha();
        config.setEnableSubmitCaptcha(submitCaptchaEnabled);
        config.setApplyEmailRequired(verificationConfig == null
            || verificationConfig.isApplyEmailRequired());
        config.setApplySendCaptcha(submitCaptchaEnabled
            && (verificationConfig == null || verificationConfig.isApplySendCaptcha()));
        config.setOfficialApplyCode(verificationConfig == null
            || verificationConfig.getOfficialApplyCode() == null
            ? "" : verificationConfig.getOfficialApplyCode());
        config.setClaimEmailRequired(verificationConfig == null
            || verificationConfig.isClaimEmailRequired());
        config.setWithdrawEmailRequired(verificationConfig == null
            || verificationConfig.isWithdrawEmailRequired());
        config.setWithdrawSendCaptcha(submitCaptchaEnabled
            && (verificationConfig == null || verificationConfig.isWithdrawSendCaptcha()));
        // 认领发码图码：verification -> claim -> basic，逐级回退；同时受总开关约束
        config.setClaimSendCaptcha(submitCaptchaEnabled && (verificationConfig != null
            ? verificationConfig.isClaimSendCaptcha()
            : (claimConfig != null ? claimConfig.isClaimSendCaptcha() : basic.isClaimSendCaptcha())));

        // 前台展示：学校显示方式 + 卡片列数 + 已认证徽标，独立设置组，缺省用 effective 方法回退默认值
        var displayConfig = display.orElse(null);
        config.setSchoolDisplayMode(displayConfig == null
            ? null : displayConfig.getSchoolDisplayMode());
        config.setCardColumns(displayConfig == null ? null : displayConfig.getCardColumns());
        config.setShowVerifiedBadge(displayConfig == null
            ? null : displayConfig.getShowVerifiedBadge());
        config.setVerifiedStyle(displayConfig == null
            ? null : displayConfig.getVerifiedStyle());
        config.setBadgeFoilDesktop(displayConfig == null
            ? null : displayConfig.getBadgeFoilDesktop());
        config.setBadgeFoilMobile(displayConfig == null
            ? null : displayConfig.getBadgeFoilMobile());
        config.setPinnedGroupNames(displayConfig == null
            ? null : displayConfig.getPinnedGroupNames());
        config.setIpRegionGroupFirst(displayConfig == null
            ? null : displayConfig.getIpRegionGroupFirst());

        // 覆盖在校生：独立设置组，缺省全开，未配置组时沿用 BasicConfig 默认值
        var studentCountConfig = studentCount.orElse(null);
        if (studentCountConfig != null) {
            config.setStudentCountEnabled(studentCountConfig.isStudentCountEnabled());
            config.setStudentCountAiEnabled(studentCountConfig.isStudentCountAiEnabled());
            config.setStudentCountDelayMinutes(studentCountConfig.getStudentCountDelayMinutes());
            config.setStudentCountRetryHour(studentCountConfig.getStudentCountRetryHour());
            config.setStudentCountRetryMinute(studentCountConfig.getStudentCountRetryMinute());
            config.setStudentCountMonthlyDay(studentCountConfig.getStudentCountMonthlyDay());
        }

        return config;
    }
}
