package run.halo.members;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;
import run.halo.members.service.ClaimTokenService;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.service.MemberDirectMailService;
import run.halo.members.utils.EmailUtils;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.MARK_AS_NOTIFIED;
import static run.halo.members.MemberConstant.REVIEW_DESCRIPTION;
import static run.halo.members.MemberConstant.REVIEW_ACTION;
import static run.halo.members.MemberConstant.REVIEW_ACTION_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_REJECT;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.USER_MEMBER_CLAIM_LINK;

/**
 * 成员通知发布器
 * @since 1.0.34
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationReasonPublisher {

    /**
     * 通知发布超时上限。通知中心卡住时不能让异步线程无限 pending，
     * 与 {@code MemberWithdrawEndpoint#NOTIFY_TIMEOUT} 保持同一口径。
     */
    private static final Duration NOTIFY_TIMEOUT = Duration.ofSeconds(28); // 内层 SMTP 单次 12s + 1 次重试退避 2s = 26s，外层 28s 不截断且总预算 < 40s（HALO-220）

    /** 插件生命周期开关：停用后不再发起任何异步邮件（含已排队等待发送的）。 */
    static final AtomicBoolean ACTIVE = new AtomicBoolean(true);

    @PostConstruct
    void markActive() {
        ACTIVE.set(true);
    }

    @PreDestroy
    void markInactive() {
        ACTIVE.set(false);
    }

    private final ExtensionClient client;
    private final MemberDirectMailService memberDirectMailService;
    private final SettingConfigMember settingConfigMember;
    private final NotificationCenter notificationCenter;
    private final run.halo.members.service.NotificationOutboxStore outboxStore;
    private final AdminMemberSubmitNoticeReasonPublisher adminMemberSubmitNoticeReasonPublisher;
    private final UserMemberSubmitNoticeReasonPublisher userMemberSubmitNoticeReasonPublisher;
    private final ReviewMemberSubmitNoticeReasonPublisher reviewMemberSubmitNoticeReasonPublisher;
    private final ReviewMemberRejectNoticeReasonPublisher reviewMemberRejectNoticeReasonPublisher;
    private final ReviewMemberOfflineNoticeReasonPublisher reviewMemberOfflineNoticeReasonPublisher;
    private final ClaimLinkNoticeReasonPublisher claimLinkNoticeReasonPublisher;

    @Async
    @EventListener(MemberEvent.class)
    public void onMemberSubmitted(MemberEvent event) {
        if (!ACTIVE.get()) {
            return;
        }
        Member member = event.getMember();
        log.info("处理成员提交事件: {}", member.getMetadata().getName());
        // 全链路响应式组合，不再在 @Async 线程里串行 block(40s) 占满批量审核线程池（HALO-195）
        AsyncTaskRegistry.track(handleSubmitted(event).subscribe());
    }

    /** 提交事件的响应式处理链；单独暴露给测试以便同步验证组合结果。 */
    Mono<Void> handleSubmitted(MemberEvent event) {
        Member member = event.getMember();
        return settingConfigMember.getBasicConfig()
            .timeout(Duration.ofSeconds(5))
            .onErrorResume(error -> Mono.empty())
            .flatMap(config -> {
                boolean notifyAdmin = config.isEnableAdminNotification()
                    && StringUtils.isNotBlank(config.getAdminUsername());
                boolean emailAdmin = config.isSendEmail()
                    && StringUtils.isNotBlank(config.getAdminEmail());
                var sends = new java.util.ArrayList<Mono<Void>>();
                String reviewToken = event.getReviewToken();
                if (notifyAdmin) {
                    emitAdminInSiteNotice(member, config);
                }
                if (emailAdmin) {
                    sends.add(adminMemberSubmitNoticeReasonPublisher.publishReasonBy(member,
                            StringUtils.defaultString(config.getAdminUsername()),
                            StringUtils.defaultString(config.getAdminEmail()), reviewToken)
                        .onErrorResume(error -> {
                            log.warn("管理员提交通知投递失败，已入 outbox（member={}）: {}",
                                member.getMetadata().getName(), error.toString());
                            outboxStore.enqueueMail(ADMIN_MEMBER_SUBMIT,
                                Map.of("adminUsername", StringUtils.defaultString(config.getAdminUsername()),
                                    "adminEmail", StringUtils.defaultString(config.getAdminEmail()),
                                    "memberName", StringUtils.defaultString(member.getMetadata().getName()),
                                    "displayName", StringUtils.defaultString(member.getSpec().getDisplayName())),
                                StringUtils.defaultString(config.getAdminEmail()));
                            return Mono.empty();
                        }));
                }
                var status = member.getSpec().getStatus();
                String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
                    member.getSpec().getQq());
                if (config.isSendEmail() && StringUtils.isNotEmpty(email)
                    && "PENDING".equals(status)) {
                    sends.add(userMemberSubmitNoticeReasonPublisher.publishReasonBy(member, email)
                        .onErrorResume(error -> {
                            log.warn("用户提交通知投递失败，已入 outbox（member={}）: {}",
                                member.getMetadata().getName(), error.toString());
                            outboxStore.enqueueMail(USER_MEMBER_SUBMIT,
                                Map.of("memberName", StringUtils.defaultString(member.getMetadata().getName()),
                                    "displayName", StringUtils.defaultString(member.getSpec().getDisplayName()),
                                    "school", StringUtils.defaultString(member.getSpec().getSchool()),
                                    "qq", StringUtils.defaultString(member.getSpec().getQq()),
                                    "groupName", displayGroupName(client, member.getSpec().getGroupName()),
                                    "email", StringUtils.defaultString(email)),
                                email);
                            return Mono.empty();
                        }));
                }
                return sends.isEmpty() ? Mono.<Void>empty() : Mono.when(sends);
            })
            .onErrorResume(error -> {
                log.warn("成员提交通知处理失败（member={}）: {}",
                    member.getMetadata().getName(), error.toString());
                return Mono.empty();
            });
    }

    /**
     * 邮件里的「申请分组」要给人看，不能露内部 ID（member-group-xxx）。
     * 查不到分组或没配显示名时回退原值，避免通知因展示问题失败。
     */
    static String displayGroupName(ExtensionClient client, String groupId) {
        if (StringUtils.isBlank(groupId)) {
            return "";
        }
        try {
            var group = client.fetch(MemberGroup.class, groupId);
            if (group.isEmpty() || group.get().getSpec() == null) {
                return groupId;
            }
            return StringUtils.defaultIfBlank(group.get().getSpec().getDisplayName(), groupId);
        } catch (Exception error) {
            log.debug("分组显示名解析失败，回退原值 {}: {}", groupId, error.toString());
            return groupId;
        }
    }

    /**
     * 真正向 Halo 通知中心投递一条管理员站内通知（HALO-053）。
     *
     * <p>完全异步非阻塞，通知中心失败只记日志，不影响邮件分支或用户通知；
     * 属性与 {@code notification.yaml} 中 admin-member-submit 的声明一致。</p>
     */
    private void emitAdminInSiteNotice(Member member,
        SettingConfigMember.BasicConfig config) {
        try {
            var spec = member.getSpec();
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            var attrs = new run.halo.app.notification.ReasonAttributes();
            attrs.put("adminUsername", StringUtils.defaultString(config.getAdminUsername()));
            // 绑定订阅 expression 到具体 submit，杜绝历史申请人串收他人通知（HALO-244）
            attrs.put("memberName", StringUtils.defaultString(member.getMetadata().getName()));
            attrs.put("adminEmail", StringUtils.defaultString(config.getAdminEmail()));
            attrs.put("displayName", StringUtils.defaultString(spec.getDisplayName()));
            attrs.put("email", StringUtils.defaultString(
                EmailUtils.resolveEmail(spec.getEmail(), spec.getQq())));
            attrs.put("school", StringUtils.defaultString(spec.getSchool()));
            attrs.put("qq", StringUtils.defaultString(spec.getQq()));
            attrs.put("groupName", displayGroupName(client, spec.getGroupName()));
            attrs.put("autoApproved", "APPROVED".equals(spec.getStatus()));
            attrs.put("reviewUrl", "/console/members");
            attrs.put("reviewDescription", StringUtils.defaultString(
                annotations.get(REVIEW_DESCRIPTION)));
            var subject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title("新成员申请：" + StringUtils.defaultString(spec.getDisplayName()))
                .url("/console/members")
                .build();
            var reason = new Reason();
            var reasonSpec = new Reason.Spec();
            reasonSpec.setReasonType(ADMIN_MEMBER_SUBMIT);
            reasonSpec.setSubject(subject);
            reasonSpec.setAttributes(attrs);
            reason.setSpec(reasonSpec);
            Mono<Void> emission = notificationCenter.notify(reason);
            if (emission != null) {
                AsyncTaskRegistry.track(emission.timeout(Duration.ofSeconds(10))
                    .subscribe(ignored -> log.debug("管理员站内通知已投递: {}",
                            member.getMetadata().getName()),
                        error -> {
                            log.warn("管理员站内通知投递失败，已入 outbox（member={}）: {}",
                                member.getMetadata().getName(), error.toString());
                            outboxStore.enqueueInSiteNotice(ADMIN_MEMBER_SUBMIT, attrs,
                                subject.getTitle(), subject.getUrl());
                        }));
            }
        } catch (Exception error) {
            log.warn("构造管理员站内通知失败，已入 outbox（member={}）: {}",
                member.getMetadata().getName(), error.toString());
            outboxStore.enqueueInSiteNotice(ADMIN_MEMBER_SUBMIT,
                Map.of("adminUsername", StringUtils.defaultString(config.getAdminUsername()),
                    "memberName", StringUtils.defaultString(member.getMetadata().getName())),
                "新成员申请：" + StringUtils.defaultString(member.getSpec().getDisplayName()),
                "/console/members");
        }
    }

    @Async
    @EventListener(ReviewMemberEvent.class)
    public void onMemberReviewed(ReviewMemberEvent event) {
        if (!ACTIVE.get()) {
            return;
        }
        Member member = event.getMember();
        // 与提交侧同一口径：没有登记邮箱时回退到 `${qq}@qq.com`。
        String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
            member.getSpec().getQq());

        if (StringUtils.isEmpty(email)) {
            log.warn("成员邮箱为空，无法发送审核结果通知: {}", member.getMetadata().getName());
            return;
        }
        String memberName = member.getMetadata().getName();
        AsyncTaskRegistry.track(handleReviewed(event).subscribe(ignored -> {},
            error -> log.warn("审核通知异步投递失败: {}: {}",
                memberName, error.toString())));
    }

    /** 审核事件的响应式处理链；单独暴露给测试以便同步验证失败回滚。 */
    Mono<Void> handleReviewed(ReviewMemberEvent event) {
        Member member = event.getMember();
        String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
            member.getSpec().getQq());
        if (StringUtils.isEmpty(email)) {
            log.warn("成员邮箱为空，无法发送审核结果通知: {}", member.getMetadata().getName());
            return Mono.empty();
        }
        String memberName = member.getMetadata().getName();
        return settingConfigMember.getBasicConfig()
            .timeout(Duration.ofSeconds(5))
            .onErrorResume(error -> Mono.empty())
            .flatMap(basicConfig -> {
                if (basicConfig == null || !basicConfig.isSendEmail()) {
                    log.debug("成员邮件通知未开启，跳过审核事件: {}", memberName);
                    return Mono.empty();
                }
                var markedMember = tryMarkReviewAsNotified(memberName);
                if (markedMember.isEmpty()) {
                    log.info("成员已标记为已通知，跳过: {}", memberName);
                    return Mono.empty();
                }
                String status = member.getSpec().getStatus();
                var annotations = MetadataUtil.nullSafeAnnotations(markedMember.get());
                Mono<Void> sending;
                String reasonType;
                if ("REJECTED".equals(status)
                    && REVIEW_ACTION_OFFLINE.equals(annotations.get(REVIEW_ACTION))) {
                    reasonType = REVIEW_MEMBER_OFFLINE;
                    sending = reviewMemberOfflineNoticeReasonPublisher.publishReasonBy(markedMember.get(), email);
                } else if ("REJECTED".equals(status)) {
                    reasonType = REVIEW_MEMBER_REJECT;
                    sending = reviewMemberRejectNoticeReasonPublisher.publishReasonBy(markedMember.get(), email);
                } else {
                    reasonType = REVIEW_MEMBER_SUBMIT;
                    sending = reviewMemberSubmitNoticeReasonPublisher.publishReasonBy(markedMember.get(), email);
                }
                // 标记是发信前置防重闸门；投递失败只入持久化 outbox 重试，不再回滚标记，
                // 避免「回滚 + outbox」双通道造成同一封审核结果邮件双发（HALO-053/333）
                return sending.doOnError(error -> {
                    var failedMember = markedMember.get();
                    var failedSpec = failedMember.getSpec();
                    var failedAnnotations = MetadataUtil.nullSafeAnnotations(failedMember);
                    outboxStore.enqueueMail(reasonType, Map.of(
                        "memberName", StringUtils.defaultString(memberName),
                        "displayName", StringUtils.defaultString(failedSpec.getDisplayName()),
                        "school", StringUtils.defaultString(failedSpec.getSchool()),
                        "qq", StringUtils.defaultString(failedSpec.getQq()),
                        "groupName", displayGroupName(client, failedSpec.getGroupName()),
                        "reviewDescription", StringUtils.defaultString(
                            failedAnnotations.get(REVIEW_DESCRIPTION)),
                        "offlineReason", StringUtils.defaultIfBlank(
                            failedAnnotations.get(REVIEW_DESCRIPTION), "管理员未填写下架原因"),
                        "reviewResult", StringUtils.defaultString(status),
                        "email", StringUtils.defaultString(email)),
                        email);
                });
            });
    }

    private Optional<Member> tryMarkReviewAsNotified(String name) {
        var memberOpt = client.fetch(Member.class, name);
        if (memberOpt.isEmpty()) {
            return Optional.empty();
        }
        var member = memberOpt.get();
        if (!isReviewedStatus(member.getSpec().getStatus())) {
            return Optional.empty();
        }
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        String marker = reviewNotificationMarker(member);
        if (marker.equals(annotations.get(MARK_AS_NOTIFIED))) {
            return Optional.empty();
        }
        annotations.put(MARK_AS_NOTIFIED, marker);
        client.update(member);
        return Optional.of(member);
    }

    private boolean isReviewedStatus(String status) {
        return "APPROVED".equals(status) || "REJECTED".equals(status);
    }

    private String reviewNotificationMarker(Member member) {
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        String status = StringUtils.defaultString(member.getSpec().getStatus());
        String reviewDescription = StringUtils.defaultString(annotations.get(REVIEW_DESCRIPTION));
        String reviewAction = StringUtils.defaultString(annotations.get(REVIEW_ACTION));
        return status + ":" + reviewAction + ":" + Integer.toHexString(reviewDescription.hashCode());
    }

    /**
     * 向成员发送认领链接邮件
     *
     * @param member 成员
     * @param claimUrl 认领链接
     * @return 发送结果；成员未登记邮箱或邮件通知失败时以异常信号返回，交由调用方如实上报
     */
    public Mono<Void> publishClaimLinkNotice(Member member, String claimUrl) {
        String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
            member.getSpec().getQq());
        if (StringUtils.isEmpty(email)) {
            return Mono.error(new NoMemberEmailException(member.getMetadata().getName()));
        }
        return claimLinkNoticeReasonPublisher.publishReasonBy(member, email, claimUrl);
    }

    /**
     * 成员没有可用于接收通知的邮箱
     */
    public static class NoMemberEmailException extends RuntimeException {
        public NoMemberEmailException(String memberName) {
            super("成员 " + memberName + " 未登记邮箱，无法发送邮件");
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class AdminMemberSubmitNoticeReasonPublisher {
        private final ExtensionClient client;
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;

        public Mono<Void> publishReasonBy(Member member, String adminUsername, String adminEmail) {
            return publishReasonBy(member, adminUsername, adminEmail, "");
        }

        public Mono<Void> publishReasonBy(Member member, String adminUsername, String adminEmail, String reviewToken) {
            if (!ACTIVE.get()) {
                return Mono.empty();
            }
            String url = externalLinkProcessor.processLink("/console/members");
            var spec = member.getSpec();
            String memberEmail = EmailUtils.resolveEmail(spec.getEmail(), spec.getQq());
            String reviewBase = "";
            if (StringUtils.isNotBlank(reviewToken)) {
                reviewBase = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/submit/review?token="
                    + java.net.URLEncoder.encode(reviewToken, java.nio.charset.StandardCharsets.UTF_8);
            }
            final String approveUrl = StringUtils.isBlank(reviewBase)
                ? "" : externalLinkProcessor.processLink(reviewBase + "&action=approve");
            final String rejectUrl = StringUtils.isBlank(reviewBase)
                ? "" : externalLinkProcessor.processLink(reviewBase + "&action=reject");

            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();
                
            var attributes = AdminReasonData.builder()
                .adminUsername(adminUsername)
                .adminEmail(adminEmail)
                .email(memberEmail)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .groupName(displayGroupName(client, spec.getGroupName()))
                .autoApproved("APPROVED".equals(spec.getStatus()))
                .reviewUrl(url)
                .approveUrl(approveUrl)
                .rejectUrl(rejectUrl)
                .website(spec.getWebsite() != null ? spec.getWebsite() : "")
                .description(spec.getDescription() != null ? spec.getDescription() : "")
                .build();
            return memberDirectMailService.send(ADMIN_MEMBER_SUBMIT,
                    ReasonDataConverter.toAttributeMap(attributes), adminEmail)
                .timeout(NOTIFY_TIMEOUT);
        }

        @Builder
        record AdminReasonData(String adminUsername, String adminEmail, String email, String displayName, String school,
                          String qq, String groupName, Boolean autoApproved,
                          String reviewUrl, String approveUrl, String rejectUrl, String website, String description) {
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class UserMemberSubmitNoticeReasonPublisher {
        private final ExtensionClient client;
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;

        public Mono<Void> publishReasonBy(Member member, String email) {
            if (!ACTIVE.get()) {
                return Mono.empty();
            }
            String url = externalLinkProcessor.processLink("/members");
            var spec = member.getSpec();
            
            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();
                
            var attributes = UserReasonData.builder()
                .email(email)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .groupName(displayGroupName(client, spec.getGroupName()))
                .memberUrl(url)
                .build();
            return memberDirectMailService.send(USER_MEMBER_SUBMIT,
                    ReasonDataConverter.toAttributeMap(attributes), email)
                .timeout(NOTIFY_TIMEOUT);
        }

        @Builder
        record UserReasonData(String email, String displayName, String school, String qq,
                          String groupName, String memberUrl) {
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class ReviewMemberSubmitNoticeReasonPublisher {
        private final ExtensionClient client;
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;
        private final ClaimTokenService claimTokenService;

        /**
         * 申请时没填好友链接（qm.qq.com）的新成员：审核通过邮件里多一枚「补全好友链接」按钮，
         * 指向一次性认领页 /claim?token=...（上传二维码或手填链接，落库后即为主链接）。
         * 已有 qm 链接的成员不发按钮，也不生成令牌。
         */
        public Mono<Void> publishReasonBy(Member member, String email) {
            if (!ACTIVE.get()) {
                return Mono.empty();
            }
            var spec = member.getSpec();
            if (StringUtils.isNotBlank(spec.getQqFriendLink())) {
                return sendMail(member, email, null);
            }
            return claimTokenService.generateToken(member.getMetadata().getName(), null)
                .flatMap(token -> sendMail(member, email, token))
                .onErrorResume(error -> {
                    log.warn("生成补全链接令牌失败，审核通过邮件不带补全按钮: {}", error.toString());
                    return sendMail(member, email, null);
                });
        }

        private Mono<Void> sendMail(Member member, String email, String claimToken) {
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            String reviewDescription = annotations.get(REVIEW_DESCRIPTION);
            String url = externalLinkProcessor.processLink("/members");
            var spec = member.getSpec();

            String claimUrl = StringUtils.isBlank(claimToken)
                ? ""
                : externalLinkProcessor.processLink("/claim?token=" + claimToken);
            String claimButtonHtml = claimUrl.isEmpty()
                ? ""
                : "<a href=\"" + claimUrl + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
                    + "style=\"display:inline-block;padding:11px 20px;border-radius:13px;border:1px solid #7E6E9C;"
                    + "color:#7E6E9C;background:#ffffff;text-decoration:none;font-size:14px;font-weight:600;\">"
                    + "补全好友链接</a>";
            String claimUrlText = claimUrl.isEmpty() ? "" : "补全好友链接：" + claimUrl;

            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();

            var attributes = ReviewSubmitReasonData.builder()
                .email(email)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .groupName(displayGroupName(client, spec.getGroupName()))
                .reviewDescription(reviewDescription)
                .approved("APPROVED".equals(spec.getStatus()))
                .memberUrl(url)
                /* 入驻成功邮件里的「点击获取工作证分享图」：
                主题的成员页支持 ?badge=<成员ID>&share=1 —— 落地即打开本人工作证，
                并自动替用户按一次「保存工作证」，直接出分享图。
                成员 ID 用 metadata.name，前端卡片上的 data-member-id 就是它。 */
                .badgeUrl(url + "?badge=" + member.getMetadata().getName() + "&share=1")
                .joinedAt(joinedDate(member))
                /* 审核通过邮件里的「补全好友链接」按钮：模板用 [(${claimButtonHtml})] 占位，
                   空串时等同没有这枚按钮（轻量渲染器不支持 th:if，条件在代码里算好） */
                .claimButtonHtml(claimButtonHtml)
                .claimUrlText(claimUrlText)
                .build();
            return memberDirectMailService.send(REVIEW_MEMBER_SUBMIT,
                    ReasonDataConverter.toAttributeMap(attributes), email)
                .timeout(NOTIFY_TIMEOUT);
        }

        /** 加入时间：优先成员自己的 joinedAt，没有就退回创建时间，统一按北京时日收起 */
        private static final DateTimeFormatter JOINED_DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.of("Asia/Shanghai"));

        private static String joinedDate(Member member) {
            var spec = member.getSpec();
            String raw = spec == null ? null : spec.getJoinedAt();
            if (StringUtils.isNotBlank(raw)) {
                return raw.length() >= 10 ? raw.substring(0, 10) : raw;
            }
            Instant created = member.getMetadata().getCreationTimestamp();
            return created == null ? "" : JOINED_DATE.format(created);
        }

        @Builder
        record ReviewSubmitReasonData(String email, String displayName, String school, String qq, String groupName,
                          String reviewDescription, Boolean approved, String memberUrl, String badgeUrl,
                          String joinedAt, String claimButtonHtml, String claimUrlText) {
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class ReviewMemberRejectNoticeReasonPublisher {
        private final ExtensionClient client;
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;

        public Mono<Void> publishReasonBy(Member member, String email) {
            if (!ACTIVE.get()) {
                return Mono.empty();
            }
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            String reviewDescription = annotations.get(REVIEW_DESCRIPTION);
            String url = externalLinkProcessor.processLink("/members");
            var spec = member.getSpec();
            
            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();
                
            var attributes = ReviewRejectReasonData.builder()
                .email(email)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .groupName(displayGroupName(client, spec.getGroupName()))
                .reviewDescription(reviewDescription != null ? reviewDescription : "无")
                .memberUrl(url)
                .build();
            return memberDirectMailService.send(REVIEW_MEMBER_REJECT,
                    ReasonDataConverter.toAttributeMap(attributes), email)
                .timeout(NOTIFY_TIMEOUT);
        }

        @Builder
        record ReviewRejectReasonData(String email, String displayName, String school, String qq, String groupName,
                          String reviewDescription, String memberUrl) {
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class ReviewMemberOfflineNoticeReasonPublisher {
        private final ExtensionClient client;
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;

        public Mono<Void> publishReasonBy(Member member, String email) {
            if (!ACTIVE.get()) {
                return Mono.empty();
            }
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            String offlineReason = StringUtils.defaultIfBlank(
                annotations.get(REVIEW_DESCRIPTION), "管理员未填写下架原因");
            String url = externalLinkProcessor.processLink("/members");
            var spec = member.getSpec();

            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();

            var attributes = ReviewOfflineReasonData.builder()
                .email(email)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .groupName(displayGroupName(client, spec.getGroupName()))
                .offlineReason(offlineReason)
                .memberUrl(url)
                .build();
            return memberDirectMailService.send(REVIEW_MEMBER_OFFLINE,
                    ReasonDataConverter.toAttributeMap(attributes), email)
                .timeout(NOTIFY_TIMEOUT);
        }

        @Builder
        record ReviewOfflineReasonData(String email, String displayName, String school, String qq, String groupName,
                          String offlineReason, String memberUrl) {
        }
    }

    @Component
    @RequiredArgsConstructor
    @SuppressWarnings("deprecation")
    static class ClaimLinkNoticeReasonPublisher {
        private final MemberDirectMailService memberDirectMailService;
        private final NotificationReasonEmitter notificationReasonEmitter;
        private final ExternalLinkProcessor externalLinkProcessor;

        public Mono<Void> publishReasonBy(Member member, String email, String claimUrl) {
            var spec = member.getSpec();
            String url = externalLinkProcessor.processLink("/members");

            var reasonSubject = Reason.Subject.builder()
                .apiVersion(member.getApiVersion())
                .kind(member.getKind())
                .name(member.getMetadata().getName())
                .title(spec.getDisplayName())
                .url(url)
                .build();

            var attributes = ClaimLinkReasonData.builder()
                .email(email)
                .displayName(spec.getDisplayName())
                .school(spec.getSchool())
                .qq(spec.getQq())
                .claimUrl(claimUrl)
                .build();
            return memberDirectMailService.send(USER_MEMBER_CLAIM_LINK,
                ReasonDataConverter.toAttributeMap(attributes), email);
        }

        @Builder
        record ClaimLinkReasonData(String email, String displayName, String school, String qq,
                          String claimUrl) {
        }
    }

    static final class ReasonDataConverter {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private ReasonDataConverter() {
        }

        public static <T> Map<String, Object> toAttributeMap(T data) {
            Assert.notNull(data, "Reason attributes must not be null");
            return MAPPER.convertValue(data, new TypeReference<>() {
            });
        }
    }
}
