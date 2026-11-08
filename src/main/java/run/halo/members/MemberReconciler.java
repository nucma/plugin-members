package run.halo.members;

import java.time.Duration;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.MetadataUtil;
import static run.halo.app.extension.ExtensionUtil.addFinalizers;
import static run.halo.app.extension.ExtensionUtil.removeFinalizers;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.UserIdentity;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.FINALIZER_NAME;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_REJECT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_ACTION;
import static run.halo.members.MemberConstant.REVIEW_ACTION_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_ACTION_WITHDRAW;
import static run.halo.members.MemberConstant.REVIEW_ACTION_WITHDRAW_REJECT;
import static run.halo.members.MemberConstant.WITHDRAW_EMAIL;
import static run.halo.members.MemberConstant.WITHDRAW_REASON;
import static run.halo.members.MemberConstant.WITHDRAW_REVIEW_ACTION;
import static run.halo.members.MemberConstant.WITHDRAW_REVIEWED_AT;
import static run.halo.members.MemberConstant.WITHDRAW_STATUS_BEFORE;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_SENT;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_SENT;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.service.SettingConfigMember;

/**
 * 成员 Reconciler
 * @since 1.0.34
 */
@Slf4j
@Component
@RequiredArgsConstructor
@SuppressWarnings("deprecation")
public class MemberReconciler implements Reconciler<Reconciler.Request> {

    /** Reconciler 里所有阻塞调用的上限：超过即降级，不让 worker 卡死。 */
    private static final Duration RECONCILE_BLOCK_TIMEOUT = Duration.ofSeconds(5);

    private final ExtensionClient client;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationCenter notificationCenter;
    private final SettingConfigMember settingConfigMember;
    private final MemberFinderImpl memberFinder;

    @Override
    public Result reconcile(Request request) {
        log.info("Reconciling member: {}", request.name());
        client.fetch(Member.class, request.name())
            .ifPresent(member -> {
                if (ExtensionUtil.isDeleted(member)) {
                    log.info("Member {} is being deleted", request.name());
                    removeFinalizers(member.getMetadata(), Set.of(FINALIZER_NAME));
                    client.update(member);
                    memberFinder.evictCache();
                    return;
                }

                var spec = member.getSpec();
                if (spec == null) {
                    log.warn("Skip member {} because spec is missing", request.name());
                    return;
                }

                // 兜底失效：后台审核、批量、MCP、认领这些入口自己会清缓存，但管理员也可能
                // 直接在 Halo 后台改扩展资源，那条路径没人负责。这里只比对「是否可见 / 在哪个
                // 分组」，一致就什么都不做，避免原来「每次 reconcile 全清」把命中率打成 0。
                memberFinder.evictIfVisibleStateChanged(member);

                String email = spec.getEmail();
                String status = spec.getStatus();

                log.info("Member {} status: {}", request.name(), status);

                if (addFinalizers(member.getMetadata(), Set.of(FINALIZER_NAME))) {
                    log.info("Adding finalizers for member: {}", request.name());
                    var basicConfig = basicConfigOrNull();
                    boolean sendEmail = basicConfig != null && basicConfig.isSendEmail();

                    if (basicConfig != null && basicConfig.isEnableAdminNotification()
                        && StringUtils.isNotBlank(basicConfig.getAdminUsername())) {
                        adminNoticeSubscription(basicConfig.getAdminUsername());
                    }
                    if (sendEmail) {
                        if (StringUtils.isNotBlank(basicConfig.getAdminEmail())) {
                            adminEmailSubscription(basicConfig.getAdminEmail());
                        }
                        if (StringUtils.isNotEmpty(email) && "PENDING".equals(status)) {
                            userNoticeSubscription(email);
                        }
                    }

                    // WITHDRAW_REQUESTED 状态：清除撤回标记后恢复为PENDING
                    if ("WITHDRAW_REQUESTED".equals(status) && member.getMetadata().getAnnotations() != null
                            && member.getMetadata().getAnnotations().containsKey(WITHDRAW_REVIEWED_AT)) {
                        log.info("Member {} withdraw reviewed, resetting to PENDING", request.name());
                        // 恢复原始状态
                        String statusBefore = member.getMetadata().getAnnotations().get(WITHDRAW_STATUS_BEFORE);
                        if (StringUtils.isNotEmpty(statusBefore)) {
                            spec.setStatus(statusBefore);
                        } else {
                            spec.setStatus("PENDING");
                        }
                        // 清除撤回标记
                        member.getMetadata().getAnnotations().remove(WITHDRAW_REVIEW_ACTION);
                        member.getMetadata().getAnnotations().remove(WITHDRAW_REVIEWED_AT);
                        member.getMetadata().getAnnotations().remove(WITHDRAW_STATUS_BEFORE);
                        member.getMetadata().getAnnotations().remove(WITHDRAW_EMAIL);
                        member.getMetadata().getAnnotations().remove(WITHDRAW_REASON);
                        // 缓存只在真正写入之后失效。放在 update 之前，是因为 update 成功后
                        // 可能立刻有人来读；update 失败时多清一次只是多一次查询，无害。
                        memberFinder.evictCache();
                        client.update(member);
                        return;
                    }

                    boolean publishSubmission = tryMarkSubmissionAsNotified(member);
                    if (publishSubmission) {
                        memberFinder.evictCache();
                    }
                    client.update(member);
                    if (publishSubmission) {
                        log.info("Publishing MemberEvent for: {}", request.name());
                        eventPublisher.publishEvent(new MemberEvent(this, member));
                    }
                    return;
                }

                if ("REJECTED".equals(status) || "APPROVED".equals(status)) {
                    String reviewAction = member.getMetadata().getAnnotations() == null
                        ? null
                        : member.getMetadata().getAnnotations().get(REVIEW_ACTION);
                    if (REVIEW_ACTION_WITHDRAW.equals(reviewAction)
                        || REVIEW_ACTION_WITHDRAW_REJECT.equals(reviewAction)) {
                        log.info("Member {} withdraw flow already sends its own notification", request.name());
                        return;
                    }
                    if (!tryConsumeReviewNotification(member)) {
                        log.debug("Member {} has no pending review notification", request.name());
                        return;
                    }
                    // 状态审批通过/驳回会改变前台可见集合，必须让列表缓存失效
                    memberFinder.evictCache();
                    client.update(member);
                    log.info("Member {} status changed to: {}, publishing ReviewMemberEvent", request.name(), status);
                    var basicConfig = basicConfigOrNull();
                    boolean sendEmail = basicConfig != null && basicConfig.isSendEmail();
                    if (sendEmail && StringUtils.isNotEmpty(email)) {
                        reviewNoticeSubscription(email, status, reviewAction);
                    }
                    eventPublisher.publishEvent(new ReviewMemberEvent(this, member));
                } else {
                    log.info("Member {} status is: {}, no review event needed", request.name(), status);
                }
            });
        return Result.doNotRetry();
    }

    void adminNoticeSubscription(String username) {
        subscribeUserNotification(username, ADMIN_MEMBER_SUBMIT, "adminUsername");
    }

    void adminEmailSubscription(String email) {
        subscribeEmailNotification(email, ADMIN_MEMBER_SUBMIT, "adminEmail");
    }

    static boolean tryMarkSubmissionAsNotified(Member member) {
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        if (!SUBMISSION_NOTIFICATION_PENDING.equals(annotations.get(SUBMISSION_NOTIFICATION))) {
            return false;
        }
        annotations.put(SUBMISSION_NOTIFICATION, SUBMISSION_NOTIFICATION_SENT);
        return true;
    }

    static boolean tryConsumeReviewNotification(Member member) {
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        if (!REVIEW_NOTIFICATION_PENDING.equals(annotations.get(REVIEW_NOTIFICATION))) {
            return false;
        }
        annotations.put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_SENT);
        return true;
    }

    void userNoticeSubscription(String email) {
        subscribeEmailNotification(email, USER_MEMBER_SUBMIT, "email");
    }

    void reviewNoticeSubscription(String email, String status, String reviewAction) {
        String reasonType;
        if ("APPROVED".equals(status)) {
            reasonType = REVIEW_MEMBER_SUBMIT;
        } else if (REVIEW_ACTION_OFFLINE.equals(reviewAction)) {
            reasonType = REVIEW_MEMBER_OFFLINE;
        } else {
            reasonType = REVIEW_MEMBER_REJECT;
        }
        subscribeEmailNotification(email, reasonType, "email");
    }

    private void subscribeUserNotification(String username, String reasonType, String propertyName) {
        subscribeNotification(UserIdentity.of(username).name(), username, reasonType, propertyName);
    }

    private void subscribeEmailNotification(String email, String reasonType, String propertyName) {
        subscribeNotification(UserIdentity.anonymousWithEmail(email).name(), email,
            reasonType, propertyName);
    }

    private void subscribeNotification(String subscriberName, String value,
        String reasonType, String propertyName) {
        try {
            var interestReason = new Subscription.InterestReason();
            interestReason.setReasonType(reasonType);
            String escapedValue = value.replace("'", "''");
            interestReason.setExpression("props.%s == '%s'".formatted(propertyName, escapedValue));
            var subscriber = new Subscription.Subscriber();
            subscriber.setName(subscriberName);
            notificationCenter.subscribe(subscriber, interestReason)
                .block(RECONCILE_BLOCK_TIMEOUT);
        } catch (Exception e) {
            log.warn("Failed to subscribe member notification for reasonType={}: {}",
                reasonType, e.getMessage());
        }
    }

    /**
     * 读取成员基础配置；超时或失败按「不发通知」降级。
     *
     * <p>Reconciler 跑在 worker 线程上，原来直接 {@code block()} 且不设上限：设置读取一旦卡住
     * （配置中心慢、DB 抖动），这个 worker 就被永久占住，后面所有成员的状态变更全部排队。
     */
    private SettingConfigMember.BasicConfig basicConfigOrNull() {
        try {
            return settingConfigMember.getBasicConfig().block(RECONCILE_BLOCK_TIMEOUT);
        } catch (Exception error) {
            log.warn("读取成员基础配置超时或失败，本次跳过通知: {}", error.toString());
            return null;
        }
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new Member())
            .build();
    }

}
