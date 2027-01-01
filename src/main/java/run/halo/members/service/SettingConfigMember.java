package run.halo.members.service;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import reactor.core.publisher.Mono;

/**
 * 成员管理插件配置服务接口
 * @since 1.0.34
 */
public interface SettingConfigMember {

    /** 「已认证」徽标的默认模板：绿色胶囊（沿用改版前的长相）。 */
    String VERIFIED_STYLE_CLASSIC = "classic";
    /** 「已认证」徽标的黑金模板：与工作证黑金版同一套配色（炭黑底 + 金箔字）。 */
    String VERIFIED_STYLE_GOLD = "gold";

    Mono<BasicConfig> getBasicConfig();

    @Data
    class BasicConfig {
        private boolean autoApprove;
        private boolean autoApproveWithdraw;
        private Integer pendingCapacity = 100;
        private boolean enableAdminNotification = true;
        private String adminUsername = "admin";
        private boolean sendEmail;
        private String adminEmail;
        /**
         * 下架/撤回申请的处理邮件抄送地址（如 support@…）。
         *
         * <p>与 adminEmail 是两个独立收件人：admin 负责决策，support 负责兜底与留档，
         * 所以两封是分别订阅发出的，不是 cc。
         */
        private String supportEmail;
        private String defaultGroupName;
        private String[] forbidSelectedGroupName;
        private boolean enableRateLimit = true;
        private Integer maxRequestsPerMinute = 10;
        private boolean enableSubmitCaptcha = true;
        private boolean enableSecurityBlocklist;
        private String blockedIpList;
        private String blockedUserAgentKeywords;
        private boolean rejectMissingUserAgent;
        private String trustedProxyCidrs = "";
        private boolean ipRegionRemoteLookup;
        private boolean autoApproveClaim = false;
        /**
         * 发送认领验证码前是否先校验图形验证码。
         *
         * <p>图形验证码不是「另一种验证方式」，认领本身始终要求邮箱验证码；
         * 它只挡在「发码」这一步前面，用来限制发码频率、防止被当作免费邮件发送器。
         */
        private boolean claimSendCaptcha = true;

        /** 自助申请是否必须邮箱验证码；关闭后表单不出现邮箱码与发码图码。 */
        private boolean applyEmailRequired = true;
        /** 自助申请发码前是否先过图形验证码；仅在邮箱验证码开启时生效。 */
        private boolean applySendCaptcha = true;
        /** 官方代录直通密码（只存在后台配置，绝不下发公开接口；为空表示关闭）。 */
        private String officialApplyCode = "";
        /** 自助认领是否必须邮箱验证码；关闭后表单不出现邮箱码与发码图码。 */
        private boolean claimEmailRequired = true;
        /** 自助下架是否必须邮箱验证码；关闭后表单不出现邮箱码与发码图码。 */
        private boolean withdrawEmailRequired = true;
        /** 自助下架发码前是否先过图形验证码；仅在邮箱验证码开启时生效。 */
        private boolean withdrawSendCaptcha = true;

        /** 覆盖在校生统计：总开关。 */
        private boolean studentCountEnabled = true;
        /** 默认勾选：允许 AI 联网检索更新在校生数；关闭时只保留人工填报。 */
        private boolean studentCountAiEnabled = true;
        /** 新成员通过后多少分钟开始检索在校生数。 */
        private Integer studentCountDelayMinutes = 5;
        /** 失败后每日重试时间（小时）。 */
        private Integer studentCountRetryHour = 4;
        /** 失败后每日重试时间（分钟）。 */
        private Integer studentCountRetryMinute = 0;
        /** 每月哪一天排队重算 AI 模式的在校生数（1-28）。 */
        private Integer studentCountMonthlyDay = 1;

        /** 成员卡学校显示方式：school=全名 / alias=简名 / name_school=名称+全称 / name_alias=名称+简称。 */
        private String schoolDisplayMode;
        /** 卡片每行列数（1-6）。 */
        private Integer cardColumns;
        /** 是否在成员卡上显示「已认证」徽标；null（未配置）按显示处理。 */
        private Boolean showVerifiedBadge;
        /** 「已认证」徽标的默认模板：classic(绿) / gold(黑金)；null（未配置）按 classic 处理。 */
        private String verifiedStyle;
        /** 邮件品牌设置（转发自 notification 组，HALO-078）。 */
        private String mailBrandLogoUrl = "";
        private String mailBrandName = "";
        private String mailBrandDomain = "";
        /** 黑金工作证金箔·电脑：video/canvas/none，null 则用默认 video。 */
        private String badgeFoilDesktop;
        /** 黑金工作证金箔·手机：video/canvas/none，null 则用默认 canvas。 */
        private String badgeFoilMobile;
        /** 成员页固定前置分组标签（逗号或换行分隔）。 */
        private String pinnedGroupNames;
        /** 是否按访客 IP 归属地优先显示地区分组标签；null（未配置）按开启处理。 */
        private Boolean ipRegionGroupFirst;

        /** 解析前置分组名列表，去重并保留填写顺序。 */
        public List<String> effectivePinnedGroupList() {
            if (pinnedGroupNames == null || pinnedGroupNames.isBlank()) {
                return List.of();
            }
            String[] parts = pinnedGroupNames.split("[,，、;；\\r\\n]+");
            java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<>();
            for (String part : parts) {
                String value = part.trim();
                if (!value.isEmpty()) {
                    ordered.add(value);
                }
            }
            return List.copyOf(ordered);
        }

        /** 未配置时默认开启 IP 归属地分组优先。 */
        public boolean effectiveIpRegionGroupFirst() {
            return ipRegionGroupFirst == null || ipRegionGroupFirst;
        }

        public int effectiveStudentCountDelayMinutes() {
            if (studentCountDelayMinutes == null || studentCountDelayMinutes < 1) {
                return 5;
            }
            return Math.min(studentCountDelayMinutes, 1440);
        }

        public int effectiveStudentCountRetryHour() {
            if (studentCountRetryHour == null || studentCountRetryHour < 0 || studentCountRetryHour > 23) {
                return 4;
            }
            return studentCountRetryHour;
        }

        public int effectiveStudentCountRetryMinute() {
            if (studentCountRetryMinute == null || studentCountRetryMinute < 0 || studentCountRetryMinute > 59) {
                return 0;
            }
            return studentCountRetryMinute;
        }

        public int effectiveStudentCountMonthlyDay() {
            if (studentCountMonthlyDay == null || studentCountMonthlyDay < 1 || studentCountMonthlyDay > 28) {
                return 1;
            }
            return studentCountMonthlyDay;
        }

        /**
         * 认领验证方式固定为「邮箱验证码」。
         *
         * <p>此前提供过 captcha / none 两个选项：图形验证码被当成「不用收邮件也能认领」的
         * 替代方案，等于把「证明你是这个 QQ 的主人」降级成「能做题」。现在图形验证码
         * 只负责限流（见 {@link #isClaimSendCaptcha()}），认领本身一律要求邮箱验证码。
         */
        public String effectiveClaimVerifyMode() {
            return "email";
        }

        /** 邮箱一律由 QQ 号推导（QQ号@qq.com），不接受成员自定义填写。 */
        public String effectiveClaimEmailMode() {
            return "qq";
        }

        /** 成员不能自定义邮箱：公开表单不出现邮箱输入框。 */
        public boolean allowsCustomEmail() {
            return false;
        }

        /** 成员不能上传头像：一律使用 QQ 官方头像。 */
        public boolean allowsCustomAvatar() {
            return false;
        }

        public int normalizedMaxRequestsPerMinute() {
            if (maxRequestsPerMinute == null || maxRequestsPerMinute < 1) {
                return 10;
            }
            return Math.min(maxRequestsPerMinute, 1000);
        }

        public int normalizedPendingCapacity() {
            if (pendingCapacity == null || pendingCapacity < 1) {
                return 100;
            }
            return Math.min(pendingCapacity, 100_000);
        }

        /**
         * 成员卡学校显示方式：school / alias / name_school / name_alias。
         * 非法或未配置时回退 name_school（名称 + 学校全称）。
         */
        public String effectiveSchoolDisplayMode() {
            if (schoolDisplayMode != null) {
                switch (schoolDisplayMode) {
                    case "school":
                    case "alias":
                    case "name_school":
                    case "name_alias":
                        return schoolDisplayMode;
                    default:
                        break;
                }
            }
            return "name_school";
        }

        /**
         * 卡片每行列数，收敛到 1-6；未配置回退 4。
         */
        public int effectiveCardColumns() {
            if (cardColumns == null || cardColumns < 1) {
                return 4;
            }
            return Math.min(cardColumns, 6);
        }

        /**
         * 是否显示「已认证」徽标。
         *
         * <p>只有显式配成 {@code false} 才关。未配置（老站点升级上来）按<b>显示</b>处理，
         * 保持升级前后的成员卡长相不变。
         */
        public boolean effectiveShowVerifiedBadge() {
            return showVerifiedBadge == null || showVerifiedBadge;
        }

        /**
         * 「已认证」徽标的默认模板，只会返回 {@code classic} 或 {@code gold}。
         *
         * <p>未配置、空串、或者后台表单里被写进了别的东西，一律回落到 {@code classic} ——
         * 主题侧拿这个值直接拼 class，返回野值会让 class 对不上、徽标变成没样式的一段字。
         */
        public String effectiveVerifiedStyle() {
            return VERIFIED_STYLE_GOLD.equalsIgnoreCase(verifiedStyle)
                ? VERIFIED_STYLE_GOLD : VERIFIED_STYLE_CLASSIC;
        }
    }

    @Data
    class BasicGroupConfig {
        public static final String GROUP = "basic";

        private boolean autoApprove;
        private boolean autoApproveWithdraw;
        private Integer pendingCapacity = 100;
        private String defaultGroupName;
        private String[] forbidSelectedGroupName = new String[0];

        // 旧版所有配置都保存在 basic，保留这些字段用于无损迁移。
        private boolean sendEmail;
        private String adminEmail;
        private boolean enableRateLimit = true;
        private Integer maxRequestsPerMinute = 10;
        private boolean enableSubmitCaptcha = true;
        private boolean enableSecurityBlocklist;
        private String blockedIpList;
        private String blockedUserAgentKeywords;
        private boolean rejectMissingUserAgent;
        private String trustedProxyCidrs = "";
        private boolean ipRegionRemoteLookup;
        private boolean autoApproveClaim = false;
        private boolean claimSendCaptcha = true;
    }

    @Data
    class NotificationGroupConfig {
        public static final String GROUP = "notification";
        private boolean enableAdminNotification = true;
        private String adminUsername = "admin";
        private boolean sendEmail;
        private String adminEmail = "";
        /** 下架申请抄送邮箱，设置页就在这个组里；不声明会永远读到默认值。 */
        private String supportEmail = "";
        /** 邮件品牌 Logo 地址；留空则按站点基址动态推导（HALO-078）。 */
        private String mailBrandLogoUrl = "";
        /** 邮件品牌名称；留空则使用站点域名（HALO-078）。 */
        private String mailBrandName = "";
        /** 邮件品牌域名；留空则按站点基址动态推导（HALO-078）。 */
        private String mailBrandDomain = "";
    }

    @Data
    class SecurityGroupConfig {
        public static final String GROUP = "security";
        private boolean enableRateLimit = true;
        private Integer maxRequestsPerMinute = 10;
        private boolean enableSubmitCaptcha = true;
        private boolean enableSecurityBlocklist;
        private String blockedIpList = "";
        private String blockedUserAgentKeywords = "";
        private boolean rejectMissingUserAgent;
        private String trustedProxyCidrs = "";
        private boolean ipRegionRemoteLookup;
    }

    /**
     * 成员认领（自助补全 QQ 加好友链接）的独立设置组。
     *
     * <p>此前认领选项写在 security 组，但代码从 basic 组读取，导致后台选择的
     * 验证方式实际从未生效。独立成组后读写同源。
     */
    @Data
    class ClaimGroupConfig {
        public static final String GROUP = "claim";
        private boolean autoApproveClaim = false;
        /** 是否在发码前校验图形验证码；与 {@code BasicConfig.claimSendCaptcha} 同源。 */
        private boolean claimSendCaptcha = true;
    }

    @Data
    class VerificationGroupConfig {
        public static final String GROUP = "verification";
        private boolean applyEmailRequired = true;
        /** 申请图形验证码总开关（旧版 enableSubmitCaptcha 同源，HALO-221；可空以便缺键回退旧组）。 */
        private Boolean enableSubmitCaptcha;
        private boolean applySendCaptcha = true;
        private String officialApplyCode = "";
        private boolean claimEmailRequired = true;
        private boolean claimSendCaptcha = true;
        private boolean withdrawEmailRequired = true;
        private boolean withdrawSendCaptcha = true;
    }

    /** 覆盖在校生统计（联网检索 + AI 提取 + 人工覆盖）的独立设置组。 */
    @Data
    class StudentCountGroupConfig {
        public static final String GROUP = "studentCount";
        private boolean studentCountEnabled = true;
        private boolean studentCountAiEnabled = true;
        private Integer studentCountDelayMinutes = 5;
        private Integer studentCountRetryHour = 4;
        private Integer studentCountRetryMinute = 0;
        private Integer studentCountMonthlyDay = 1;
    }

    /**
     * 前台展示（成员卡学校显示方式 + 卡片列数）的独立设置组。
     *
     * <p>这些是「展示类」配置，与安全/通知/申请审核无关，单独成组便于管理员
     * 区分；通过 {@code memberFinder.schoolDisplayMode()} / {@code cardColumns()}
     * 暴露给主题模板使用。</p>
     */
    @Data
    class DisplayGroupConfig {
        public static final String GROUP = "display";
        /** 成员卡学校显示方式：school=全名 / alias=简名 / name_school=名称+全称 / name_alias=名称+简称。 */
        private String schoolDisplayMode;
        /** 卡片每行列数（1-6）。 */
        private Integer cardColumns;

        /** 是否在成员卡上显示「已认证」徽标。null = 跟随默认（显示）。 */
        private Boolean showVerifiedBadge;

        /** 「已认证」徽标的默认模板：classic(绿) / gold(黑金)。null = 跟随默认（classic）。 */
        private String verifiedStyle;
        /** 黑金工作证金箔·电脑：video / canvas / none。null = 跟随默认（video）。 */
        private String badgeFoilDesktop;
        /** 黑金工作证金箔·手机：video / canvas / none。null = 跟随默认（canvas）。 */
        private String badgeFoilMobile;
        /** 成员页固定前置分组标签（逗号或换行分隔）。 */
        private String pinnedGroupNames;
        /** 是否按访客 IP 归属地优先显示地区分组标签。 */
        private Boolean ipRegionGroupFirst;
    }
}
