package run.halo.members;

/**
 * 成员管理插件常量
 * @since 1.0.34
 */
public enum MemberConstant {
    ;

    public static final String MARK_AS_NOTIFIED = "member.plugin.halo.run/mark-as-notified";

    public static final String SUBMISSION_NOTIFICATION =
        "member.plugin.halo.run/submission-notification";

    public static final String SUBMISSION_NOTIFICATION_PENDING = "pending";

    public static final String SUBMISSION_NOTIFICATION_SENT = "sent";

    public static final String REVIEW_NOTIFICATION =
        "member.plugin.halo.run/review-notification";

    public static final String REVIEW_NOTIFICATION_PENDING = "pending";

    public static final String REVIEW_NOTIFICATION_SENT = "sent";
    
    public static final String ADMIN_MEMBER_SUBMIT = "admin-member-submit";
    
    public static final String USER_MEMBER_SUBMIT = "user-member-submit";
    
    public static final String REVIEW_MEMBER_SUBMIT = "review-member-submit";
    
    public static final String REVIEW_MEMBER_REJECT = "review-member-reject";

    public static final String REVIEW_MEMBER_OFFLINE = "review-member-offline";
    
    public static final String FINALIZER_NAME = "member.plugin.halo.run/finalizer";

    /**
     * 上次已记录的学校（注解键名保持兼容存量数据）。学校变更时据此发布
     * MemberSchoolChangedEvent，触发覆盖在校生统计增量更新。
     */
    public static final String AFFINITY_SCHOOL = "member.plugin.halo.run/affinity-school";
    
    public static final String REVIEW_DESCRIPTION = "member.plugin.halo.run/review-description";

    public static final String REVIEW_ACTION = "member.plugin.halo.run/review-action";

    public static final String REVIEW_ACTION_OFFLINE = "OFFLINE";

    public static final String REVIEW_ACTION_WITHDRAW = "WITHDRAW";

    public static final String REVIEW_ACTION_WITHDRAW_REJECT = "WITHDRAW_REJECT";

    public static final String OFFLINE_AT = "member.plugin.halo.run/offline-at";

    public static final String OFFLINE_REASON = "member.plugin.halo.run/offline-reason";

    public static final String OFFLINE_SOURCE = "member.plugin.halo.run/offline-source";

    public static final String WITHDRAW_STATUS_BEFORE =
        "member.plugin.halo.run/status-before-withdraw";

    public static final String WITHDRAW_EMAIL = "member.plugin.halo.run/withdraw-email";

    public static final String WITHDRAW_REASON = "member.plugin.halo.run/withdraw-reason";

    public static final String WITHDRAW_REVIEW_ACTION =
        "member.plugin.halo.run/withdraw-review-action";

    public static final String WITHDRAW_REVIEWED_AT =
        "member.plugin.halo.run/withdraw-reviewed-at";

    /**
     * 下架审核一次性 token 的 SHA-256 摘要。
     *
     * <p>库里不存明文：注解对后台与其它插件都是可读的，存明文等于把免登录的审核权限
     * 摊在注解里。审核链接里的明文只存在于那封邮件。
     */
    public static final String WITHDRAW_TOKEN = "member.plugin.halo.run/withdraw-token";

    /** token 生成时间（ISO-8601），用于判断 14 天有效期。 */
    public static final String WITHDRAW_TOKEN_AT = "member.plugin.halo.run/withdraw-token-at";

    /**
     * 加入申请免登录审核 token 的 SHA-256 摘要与生成时间。
     * 与下架审核同样只在注解里存摘要，明文仅存在于管理员通知邮件。
     */
    public static final String SUBMIT_REVIEW_TOKEN = "member.plugin.halo.run/submit-review-token";

    public static final String SUBMIT_REVIEW_TOKEN_AT = "member.plugin.halo.run/submit-review-token-at";

    /** 免登录审核结果注解：通过/驳回都会记一笔，后台能看到来源。 */
    public static final String SUBMIT_REVIEW_ACTION = "member.plugin.halo.run/submit-review-action";

    public static final String SUBMIT_REVIEWED_AT = "member.plugin.halo.run/submit-reviewed-at";

    public static final String SUBMIT_REJECT_REASON = "member.plugin.halo.run/submit-reject-reason";

    /** 驳回理由：只出现在结果邮件与后台详情里，申请人一定会看到。 */
    public static final String WITHDRAW_REJECT_REASON =
        "member.plugin.halo.run/withdraw-reject-reason";

    // === 撤回申请相关常量 ===

    /**
     * 通知中心订阅：用户提交撤回申请后，通知管理员
     */
    public static final String ADMIN_MEMBER_WITHDRAW = "admin-member-withdraw";

    /**
     * 通知中心订阅：管理员处理撤回申请后，通知用户
     */
    public static final String USER_MEMBER_WITHDRAW_REVIEW = "user-member-withdraw-review";

    public static final String USER_MEMBER_WITHDRAW_CODE = "user-member-withdraw-code";

    /**
     * 通知中心订阅：下架申请提交成功后的受理回执（发给该成员的 QQ 邮箱）
     */
    public static final String USER_MEMBER_WITHDRAW_RECEIPT = "user-member-withdraw-receipt";

    /**
     * 通知：向成员发送认领链接
     */
    public static final String USER_MEMBER_CLAIM_LINK = "user-member-claim-link";

    /**
     * 通知：认领验证码
     */
    public static final String USER_MEMBER_CLAIM_CODE = "user-member-claim-code";

    /**
     * 通知：新成员申请加入时的邮箱验证码（发往填写的 QQ 邮箱）。
     *
     * <p>与下架验证码分开命名空间：一个是已登记成员证明身份、一个是新成员验证邮箱，
     * 邮件模板文案不同，不能复用同一个 reason。
     */
    public static final String USER_MEMBER_APPLY_CODE = "user-member-apply-code";

    /**
     * 最终保护器：用于标记成员撤回申请已处理
     */
    public static final String WITHDRAW_FINALIZER_NAME = "member.plugin.halo.run/withdraw-finalizer";
}
