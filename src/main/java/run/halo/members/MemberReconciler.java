package run.halo.members;

import java.time.Duration;
import java.time.Instant;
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
import static run.halo.members.MemberConstant.AFFINITY_SCHOOL;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_REJECT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_ACTION;
import static run.halo.members.MemberConstant.REVIEW_ACTION_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_ACTION_WITHDRAW;
import static run.halo.members.MemberConstant.REVIEW_ACTION_WITHDRAW_REJECT;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_SENT;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_SENT;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN_AT;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.utils.ReviewTokenUtil;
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
    private final run.halo.app.notification.NotificationCenter notificationCenter;
    private final SettingConfigMember settingConfigMember;
    private final MemberFinderImpl memberFinder;

    @Override
    public Result reconcile(Request request) {
        log.debug("Reconciling member: {}", request.name());
        client.fetch(Member.class, request.name())
            .ifPresent(member -> {
                if (ExtensionUtil.isDeleted(member)) {
                    log.debug("Member {} is being deleted", request.name());
                    removeFinalizers(member.getMetadata(), Set.of(FINALIZER_NAME));
                    client.update(member);
                    memberFinder.evictCache();
                    // 删除后通知在校生统计对账，旧学校不再计入公开总数
                    eventPublisher.publishEvent(new MemberRemovedEvent(this, member));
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

                // 申请表已不收集邮箱，老数据可能为空：统一按 QQ 号推导后再订阅通知。
                String email = run.halo.members.utils.EmailUtils.resolveEmail(
                    spec.getEmail(), spec.getQq());
                String status = spec.getStatus();

                log.debug("Member {} status: {}", request.name(), status);

                /* 学校变更通知「覆盖在校生统计」增量更新该校人数：
                   注解记着上次落库的学校；APPROVED 且值不同才发事件，审核中的成员不发。 */
                String school = spec.getSchool() == null ? "" : spec.getSchool().trim();
                var annotations = MetadataUtil.nullSafeAnnotations(member);
                String trackedSchool = annotations.get(AFFINITY_SCHOOL);
                boolean hadTrackedSchool = annotations.containsKey(AFFINITY_SCHOOL);
                // 老数据没有注解时只补记，不当成「学校变更」：否则插件升级会把全部已通过成员
                // 一次性塞进增量队列。真正的变更是「原来有值、现在不同」。
                boolean schoolChanged = "APPROVED".equals(status) && hadTrackedSchool
                    && !school.equals(trackedSchool == null ? "" : trackedSchool);
                boolean schoolAnnotationAdded = false;
                if ("APPROVED".equals(status) && !hadTrackedSchool) {
                    annotations.put(AFFINITY_SCHOOL, school);
                    schoolAnnotationAdded = true;
                }
                if (schoolChanged) {
                    annotations.put(AFFINITY_SCHOOL, school);
                }
                boolean finalizerAdded = addFinalizers(member.getMetadata(), Set.of(FINALIZER_NAME));

                if (finalizerAdded) {
                    log.debug("Adding finalizers for member: {}", request.name());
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
                    // 撤回审核的状态恢复由 MemberWithdrawReviewService 在写入时完成。
                    // 这里原本还有一段「WITHDRAW_REQUESTED + 已审核标记 → 恢复原状态」的兜底，
                    // 但它被放在 addFinalizers 为 true 的分支里：只有「本次刚补上 finalizer」时
                    // 才会进入，而已有 finalizer 的成员永远走不到，等于死代码（见
                    // MemberReconcilerTest#withdrawRequestedWithExistingFinalizerKeepsStatus）。

                    // 提交通知标记只改注解，不影响前台可见集合，无需清列表缓存。
                    boolean publishSubmission = tryMarkSubmissionAsNotified(member);
                    // 审核 token 必须与通知标记在同一次 update 落库：之前放在 MemberEvent
                    // 监听器里再写，会和这次 update 撞乐观锁，或随后被旧对象覆盖，链接静默消失。
                    String reviewToken = "";
                    if (publishSubmission && "PENDING".equals(status)) {
                        try {
                            reviewToken = ReviewTokenUtil.newToken(request.name());
                            annotations.put(SUBMIT_REVIEW_TOKEN, ReviewTokenUtil.sha256(reviewToken));
                            annotations.put(SUBMIT_REVIEW_TOKEN_AT, Instant.now().toString());
                        } catch (Exception error) {
                            log.warn("加入申请审核 token 生成失败（管理员仍可登录后台审核）: {}",
                                error.toString());
                            reviewToken = "";
                        }
                    }
                    client.update(member);
                    if (schoolChanged) {
                        eventPublisher.publishEvent(new MemberSchoolChangedEvent(this, member));
                    }
                    if (publishSubmission) {
                        log.debug("Publishing MemberEvent for: {}", request.name());
                        eventPublisher.publishEvent(new MemberEvent(this, member, reviewToken));
                    }
                    return;
                }

                /* 审核路径下面还要消费通知标记并再 update 一次；学校变更若撞上同一轮审核，
                   注解由那次 update 一起落库，事件也由 ReviewMemberEvent 统一安排，避免重复。 */
                // 仅补齐学校注解、无其他变化的老成员也必须落库：
                // 不落库的话下次改校时库里仍没有基线，学校变更事件不会触发
                if ((schoolChanged || schoolAnnotationAdded)
                    && !REVIEW_NOTIFICATION_PENDING.equals(annotations.get(REVIEW_NOTIFICATION))) {
                    client.update(member);
                    if (schoolChanged) {
                        eventPublisher.publishEvent(new MemberSchoolChangedEvent(this, member));
                    }
                    return;
                }

                if ("REJECTED".equals(status) || "APPROVED".equals(status)) {
                    String reviewAction = member.getMetadata().getAnnotations() == null
                        ? null
                        : member.getMetadata().getAnnotations().get(REVIEW_ACTION);
                    if (REVIEW_ACTION_WITHDRAW.equals(reviewAction)
                        || REVIEW_ACTION_WITHDRAW_REJECT.equals(reviewAction)) {
                        // 撤回流程自己发通知，但本轮补记的学校注解仍要落库（HALO-074）
                        if ((schoolChanged || schoolAnnotationAdded)
                            && !REVIEW_NOTIFICATION_PENDING.equals(annotations.get(REVIEW_NOTIFICATION))) {
                            client.update(member);
                            if (schoolChanged) {
                                eventPublisher.publishEvent(new MemberSchoolChangedEvent(this, member));
                            }
                        }
                        log.debug("Member {} withdraw flow already sends its own notification", request.name());
                        return;
                    }
                    if (!tryConsumeReviewNotification(member)) {
                        log.debug("Member {} has no pending review notification", request.name());
                        return;
                    }
                    // 状态审批通过/驳回会改变前台可见集合，必须让列表缓存失效
                    memberFinder.evictCache();
                    client.update(member);
                    log.debug("Member {} status changed to: {}, publishing ReviewMemberEvent", request.name(), status);
                    var basicConfig = basicConfigOrNull();
                    boolean sendEmail = basicConfig != null && basicConfig.isSendEmail();
                    if (sendEmail && StringUtils.isNotEmpty(email)) {
                        reviewNoticeSubscription(email, status, reviewAction);
                    }
                    eventPublisher.publishEvent(new ReviewMemberEvent(this, member));
                } else {
                    log.debug("Member {} status is: {}, no review event needed", request.name(), status);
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

    /**
     * 为指定 Halo 用户/匿名邮箱注册站内通知订阅（HALO-053）。
     *
     * <p>此前这里是空方法，导致「管理员站内通知」开关打开后管理员收不到任何站内通知。
     * 订阅通过 Halo NotificationCenter 注册，异步执行并限时，避免拖慢 Reconciler worker。</p>
     */
    private void subscribeNotification(String subscriberName, String value,
        String reasonType, String propertyName) {
        if (StringUtils.isBlank(subscriberName) || StringUtils.isBlank(reasonType)) {
            return;
        }
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(subscriberName);
        var interest = new Subscription.InterestReason();
        interest.setReasonType(reasonType);
        AsyncTaskRegistry.track(notificationCenter.subscribe(subscriber, interest)
            .timeout(RECONCILE_BLOCK_TIMEOUT)
            .subscribe(subscription -> log.debug("已注册站内通知订阅: {} -> {}",
                    subscriberName, reasonType),
                error -> log.warn("注册站内通知订阅失败: {} -> {}: {}",
                    subscriberName, reasonType, error.toString())));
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
