package run.halo.members.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.ReasonAttributes;
import run.halo.app.notification.UserIdentity;
import run.halo.members.Member;
import run.halo.members.MemberGroup;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.ReviewTokenUtil;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_WITHDRAW;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_REJECT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN;
import static run.halo.members.MemberConstant.USER_MEMBER_APPLY_CODE;
import static run.halo.members.MemberConstant.USER_MEMBER_CLAIM_CODE;
import static run.halo.members.MemberConstant.USER_MEMBER_CLAIM_LINK;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.USER_MEMBER_WITHDRAW_CODE;
import static run.halo.members.MemberConstant.USER_MEMBER_WITHDRAW_RECEIPT;
import static run.halo.members.MemberConstant.USER_MEMBER_WITHDRAW_REVIEW;

/**
 * 持久化通知 outbox：站内订阅注册、管理员站内通知与邮件投递失败时落库（ConfigMap），
 * 由守护定时任务按周期补发，重启后不丢（HALO-053/195/244/249/332/333/334）。
 *
 * <p>所有 ConfigMap 读写与投递都在独立 boundedElastic worker 上串行执行，
 * 事件循环线程只做入队；409 乐观锁冲突时重新读取并合并，不覆盖并发写入。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationOutboxStore {

    public static final String NAME = "plugin-members-notification-outbox";
    private static final String KEY = "jobs";
    private static final String CLEANUP_MARKER_NAME = "plugin-members-legacy-subscription-cleanup";
    private static final String CLEANUP_MARKER_KEY = "done";
    private static final int MAX_JOBS = 500;
    private static final int MAX_ATTEMPTS = 20;
    private static final int ENQUEUE_RETRIES = 3;
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration MAX_AGE = Duration.ofDays(7);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 历史匿名邮箱订阅曾用于成员申请/审核/认领/撤回链路，现邮件均由插件直发。
     * 一次性清理这些订阅，避免历史申请人串收他人申请/审核/验证码（HALO-244/334）。
     * 与 {@code MemberConstant} 中的全部通知 reason 对齐。
     */
    static final Set<String> LEGACY_ANONYMOUS_MEMBER_REASONS = Set.of(
        ADMIN_MEMBER_SUBMIT, USER_MEMBER_SUBMIT, REVIEW_MEMBER_SUBMIT,
        REVIEW_MEMBER_REJECT, REVIEW_MEMBER_OFFLINE,
        ADMIN_MEMBER_WITHDRAW, USER_MEMBER_WITHDRAW_REVIEW,
        USER_MEMBER_WITHDRAW_CODE, USER_MEMBER_WITHDRAW_RECEIPT,
        USER_MEMBER_CLAIM_LINK, USER_MEMBER_CLAIM_CODE, USER_MEMBER_APPLY_CODE,
        "admin-member-claim-profile");

    private final ReactiveExtensionClient client;
    private final ExtensionClient syncClient;
    private final MemberDirectMailService mailService;
    private final NotificationCenter notificationCenter;
    private final ExternalLinkProcessor externalLinkProcessor;
    /** 尚未落库的入队任务：停用前排空持久化，避免 pending 丢弃（HALO-073）。 */
    private final java.util.Queue<OutboxJob> pendingEnqueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final Scheduler.Worker writer = Schedulers.boundedElastic().createWorker();
    private volatile boolean closed;

    @PostConstruct
    public void register() {
        // 清理历史匿名订阅，杜绝串收他人申请/审核/验证码通知（HALO-244/334）
        writer.schedule(this::cleanupLegacySubscriptionsBlocking);
        writer.schedule(this::flushBlocking);
    }

    @PreDestroy
    public void unregister() {
        closed = true;
        // 停用前把尚未落库的入队任务排空写进 ConfigMap（只持久化不投递），重启后由 flush 补发
        try {
            OutboxJob job;
            while ((job = pendingEnqueue.poll()) != null) {
                appendAndPersist(job);
            }
        } catch (Exception error) {
            log.warn("通知 outbox 停用排空失败: {}", error.toString());
        }
        writer.dispose();
    }

    public void enqueueMail(String reasonType, Map<String, Object> attributes, String to) {
        if (closed || to == null || to.isBlank()) {
            return;
        }
        Map<String, Object> safe = attributes == null
            ? new HashMap<>() : new HashMap<>(attributes);
        // 令牌绝不明文落 ConfigMap；补发时按成员当前状态重签（HALO-333）
        safe.remove("reviewToken");
        enqueue(new OutboxJob("mail", reasonType, to, "", "", safe, ""));
    }

    public void enqueueSubscription(String username, String submitName) {
        if (closed || username == null || username.isBlank()) {
            return;
        }
        enqueue(new OutboxJob("subscription", ADMIN_MEMBER_SUBMIT, "", username,
            submitName == null ? "" : submitName, Map.of(), ""));
    }

    public void enqueueInSiteNotice(String reasonType, Map<String, Object> attributes,
        String title, String url) {
        if (closed || attributes == null) {
            return;
        }
        enqueue(new OutboxJob("in-site", reasonType, "", "", "",
            new HashMap<>(attributes), title + "\n" + (url == null ? "" : url)));
    }

    private void enqueue(OutboxJob job) {
        pendingEnqueue.add(job);
        writer.schedule(() -> {
            if (pendingEnqueue.remove(job)) {
                appendAndPersist(job);
            }
        });
    }

    /** 由守护定时任务周期重试持久化 outbox 中未成功的投递。 */
    public void flush() {
        if (closed) {
            return;
        }
        writer.schedule(this::flushBlocking);
    }

    private void appendAndPersist(OutboxJob job) {
        for (int attempt = 1; attempt <= ENQUEUE_RETRIES; attempt++) {
            try {
                var jobs = loadJobs();
                if (jobs.size() >= MAX_JOBS) {
                    // 优先淘汰最接近过期/重试次数最多的旧任务，并显式告警，不静默丢（HALO-053）
                    int drop = jobs.size() - MAX_JOBS + 1;
                    jobs.sort((a, b) -> Integer.compare(b.attempts(), a.attempts()));
                    for (int i = 0; i < drop && !jobs.isEmpty(); i++) {
                        var evicted = jobs.remove(jobs.size() - 1);
                        log.warn("[AUDIT][OUTBOX-EVICT] outbox 已满，淘汰最旧任务: kind={} reasonType={} attempts={}",
                            evicted.kind(), evicted.reasonType(), evicted.attempts());
                    }
                }
                jobs.add(job);
                saveJobs(jobs);
                return;
            } catch (Exception error) {
                log.warn("通知 outbox 入队失败（第 {}/{} 次重试）: {}", attempt, ENQUEUE_RETRIES,
                    error.toString());
                if (attempt == ENQUEUE_RETRIES) {
                    log.error("[AUDIT][OUTBOX-ENQUEUE-FAILED] 通知 outbox 入队最终失败，"
                        + "kind={} reasonType={} to={}: {}", job.kind(), job.reasonType(), job.to(),
                        error.toString());
                }
            }
        }
    }

    private void flushBlocking() {
        if (closed) {
            return;
        }
        List<OutboxJob> jobs;
        try {
            jobs = loadJobs();
        } catch (Exception error) {
            log.warn("通知 outbox 读取失败: {}", error.toString());
            return;
        }
        if (jobs.isEmpty()) {
            return;
        }
        var remaining = new ArrayList<OutboxJob>();
        Instant now = Instant.now();
        for (OutboxJob job : jobs) {
            if (job.attempts() >= MAX_ATTEMPTS
                || (job.createdAt() != null && now.isAfter(job.createdAt().plus(MAX_AGE)))) {
                log.warn("通知 outbox 丢弃过期任务: kind={} reasonType={}", job.kind(), job.reasonType());
                continue;
            }
            try {
                deliver(job).block(DELIVERY_TIMEOUT);
            } catch (Exception error) {
                log.warn("通知 outbox 投递失败，保留重试: kind={} reasonType={}: {}",
                    job.kind(), job.reasonType(), error.toString());
                remaining.add(job.withIncreasedAttempts());
            }
        }
        try {
            saveJobs(remaining);
        } catch (Exception error) {
            log.warn("通知 outbox 回写失败: {}", error.toString());
        }
    }

    private Mono<Void> deliver(OutboxJob job) {
        return switch (job.kind()) {
            case "mail" -> mailService.send(job.reasonType(), completeMailAttributes(job),
                job.to());
            case "subscription" -> {
                var subscriber = new Subscription.Subscriber();
                subscriber.setName(UserIdentity.of(job.username()).name());
                var interest = new Subscription.InterestReason();
                interest.setReasonType(job.reasonType());
                String expression = "props.adminUsername == '" + escape(job.username()) + "'";
                if (!job.submitName().isEmpty()) {
                    expression += " && props.memberName == '" + escape(job.submitName()) + "'";
                }
                interest.setExpression(expression);
                yield notificationCenter.subscribe(subscriber, interest).then();
            }
            case "in-site" -> {
                var attrs = new ReasonAttributes();
                attrs.putAll(job.attributes());
                var reason = new Reason();
                var spec = new Reason.Spec();
                spec.setReasonType(job.reasonType());
                spec.setAttributes(attrs);
                String[] titleAndUrl = job.extra().split("\n", 2);
                var subject = Reason.Subject.builder()
                    .apiVersion("api.member.plugin.halo.run/v1alpha1")
                    .kind("Member")
                    .name(String.valueOf(attrs.getOrDefault("memberName", "outbox")))
                    .title(titleAndUrl.length > 0 ? titleAndUrl[0] : "成员通知")
                    .url(titleAndUrl.length > 1 ? titleAndUrl[1] : "/console/members")
                    .build();
                spec.setSubject(subject);
                reason.setSpec(spec);
                yield notificationCenter.notify(reason);
            }
            default -> Mono.empty();
        };
    }

    /**
     * 补发时重建完整邮件属性：ConfigMap 中只存成员标识，不存明文审核令牌；
     * 若成员仍持有未使用的审核令牌注解，则重签一枚新令牌并生成可用的审核按钮（HALO-333）。
     */
    private Map<String, Object> completeMailAttributes(OutboxJob job) {
        var attrs = new HashMap<String, Object>(job.attributes());
        String memberName = str(attrs.get("memberName"));
        if (memberName.isEmpty()) {
            return attrs;
        }
        Member member;
        try {
            member = syncClient.fetch(Member.class, memberName).orElse(null);
        } catch (Exception error) {
            log.warn("outbox 补发重查成员失败（使用已存属性）: {}: {}", memberName, error.toString());
            return attrs;
        }
        if (member == null || member.getSpec() == null) {
            return attrs;
        }
        var spec = member.getSpec();
        var annotations = member.getMetadata() == null
            ? Map.<String, String>of()
            : run.halo.app.extension.MetadataUtil.nullSafeAnnotations(member);
        String memberEmail = EmailUtils.resolveEmail(spec.getEmail(), spec.getQq());
        String reviewUrl = externalLinkProcessor.processLink("/console/members");
        attrs.put("adminUsername", str(attrs.get("adminUsername")));
        attrs.put("adminEmail", str(attrs.get("adminEmail")));
        attrs.put("email", memberEmail.isEmpty() ? str(attrs.get("email")) : memberEmail);
        attrs.put("displayName", str(spec.getDisplayName()));
        attrs.put("school", str(spec.getSchool()));
        attrs.put("qq", str(spec.getQq()));
        attrs.put("groupName", displayGroupName(spec.getGroupName()));
        attrs.put("autoApproved", "APPROVED".equals(spec.getStatus()));
        attrs.put("reviewUrl", reviewUrl);
        attrs.put("website", str(spec.getWebsite()));
        attrs.put("description", str(spec.getDescription()));
        String token = "";
        if (ADMIN_MEMBER_SUBMIT.equals(job.reasonType())
            && annotations.containsKey(SUBMIT_REVIEW_TOKEN)) {
            token = ReviewTokenUtil.newToken(memberName);
            var mutable = run.halo.app.extension.MetadataUtil.nullSafeAnnotations(member);
            mutable.put(SUBMIT_REVIEW_TOKEN, ReviewTokenUtil.sha256(token));
            try {
                syncClient.update(member);
            } catch (Exception error) {
                log.warn("outbox 重签审核令牌失败，补发邮件不带免登录按钮: {}: {}",
                    memberName, error.toString());
                token = "";
            }
        }
        String approveUrl = token.isEmpty() ? "" : externalLinkProcessor.processLink(
            "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/submit/review?token="
                + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&action=approve");
        String rejectUrl = token.isEmpty() ? "" : externalLinkProcessor.processLink(
            "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/submit/review?token="
                + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&action=reject");
        attrs.put("approveUrl", approveUrl);
        attrs.put("rejectUrl", rejectUrl);
        String siteUrl = externalLinkProcessor.processLink("/members");
        attrs.putIfAbsent("memberUrl", siteUrl);
        attrs.putIfAbsent("badgeUrl", siteUrl + "?badge=" + memberName + "&share=1");
        attrs.putIfAbsent("claimButtonHtml", "");
        attrs.putIfAbsent("claimUrlText", "");
        attrs.putIfAbsent("reviewDescription", str(annotations.get("member.plugin.halo.run/review-description")));
        attrs.putIfAbsent("offlineReason", "管理员未填写下架原因");
        return attrs;
    }

    private String displayGroupName(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return "";
        }
        try {
            var group = syncClient.fetch(MemberGroup.class, groupId).orElse(null);
            if (group == null || group.getSpec() == null) {
                return groupId;
            }
            String name = group.getSpec().getDisplayName();
            return name == null || name.isBlank() ? groupId : name;
        } catch (Exception error) {
            return groupId;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 判定是否为需要一次性清理的历史匿名成员订阅（HALO-244/334）。
     * 只要是匿名邮箱订阅者且 reason 属于成员申请/审核/认领/撤回链路，一律清理；
     * 管理员具名订阅一律保留。
     */
    static boolean isLegacyAnonymousMemberSubscription(Subscription sub) {
        if (sub == null || sub.getSpec() == null || sub.getSpec().getReason() == null) {
            return false;
        }
        var subscriber = sub.getSpec().getSubscriber();
        String name = subscriber == null ? "" : subscriber.getName();
        if (name == null || !name.startsWith("anonymousUser#")) {
            return false;
        }
        return LEGACY_ANONYMOUS_MEMBER_REASONS.contains(sub.getSpec().getReason().getReasonType());
    }

    /** 一次性清理历史匿名订阅，逐条容错并汇总失败数；完成后打标记避免重复全扫（HALO-334）。 */
    private void cleanupLegacySubscriptionsBlocking() {
        try {
            var marker = client.fetch(ConfigMap.class, CLEANUP_MARKER_NAME)
                .block(Duration.ofSeconds(5));
            if (marker != null && marker.getData() != null
                && "true".equals(marker.getData().get(CLEANUP_MARKER_KEY))) {
                return;
            }
            var subs = client.list(Subscription.class, sub -> true, null)
                .collectList().block(Duration.ofSeconds(15));
            if (subs == null) {
                return;
            }
            int before = subs.size();
            var stale = subs.stream()
                .filter(NotificationOutboxStore::isLegacyAnonymousMemberSubscription)
                .toList();
            int failed = 0;
            int removed = 0;
            for (Subscription sub : stale) {
                try {
                    client.delete(sub).block(Duration.ofSeconds(5));
                    removed++;
                } catch (Exception error) {
                    failed++;
                    log.warn("清理单条历史匿名通知订阅失败: {}: {}",
                        sub.getMetadata() == null ? "?" : sub.getMetadata().getName(),
                        error.toString());
                }
            }
            log.info("历史匿名通知订阅清理完成（HALO-244/334）: before={}, deleted={}, failed={}, after={}",
                before, removed, failed, before - removed);
            if (failed == 0) {
                markCleanupDone();
            }
        } catch (Exception error) {
            log.warn("清理历史匿名通知订阅失败: {}", error.toString());
        }
    }

    private void markCleanupDone() {
        try {
            var cm = new ConfigMap();
            var metadata = new Metadata();
            metadata.setName(CLEANUP_MARKER_NAME);
            cm.setMetadata(metadata);
            cm.setData(Map.of(CLEANUP_MARKER_KEY, "true"));
            client.create(cm).onErrorResume(error -> client.fetch(ConfigMap.class, CLEANUP_MARKER_NAME)
                .flatMap(existing -> {
                    existing.setData(Map.of(CLEANUP_MARKER_KEY, "true"));
                    return client.update(existing);
                })).block(Duration.ofSeconds(5));
        } catch (Exception error) {
            log.warn("记录历史匿名订阅清理标记失败: {}", error.toString());
        }
    }

    private List<OutboxJob> loadJobs() {
        var cm = client.fetch(ConfigMap.class, NAME).block(Duration.ofSeconds(5));
        if (cm == null || cm.getData() == null || cm.getData().get(KEY) == null) {
            return new ArrayList<>();
        }
        String raw = cm.getData().get(KEY);
        if (raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(MAPPER.readValue(raw, new TypeReference<List<OutboxJob>>() {
            }));
        } catch (Exception error) {
            log.warn("通知 outbox 解析失败，重置: {}", error.toString());
            return new ArrayList<>();
        }
    }

    /**
     * 保存 outbox：409 冲突时重新读取并合并双方任务，避免复用旧快照覆盖并发写入（HALO-053）。
     */
    private void saveJobs(List<OutboxJob> jobs) {
        List<OutboxJob> current = jobs;
        for (int attempt = 1; attempt <= 4; attempt++) {
            final String raw = serialize(current);
            try {
                client.fetch(ConfigMap.class, NAME)
                    .flatMap(existing -> {
                        existing.setData(Map.of(KEY, raw));
                        return client.update(existing);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        var cm = new ConfigMap();
                        var metadata = new Metadata();
                        metadata.setName(NAME);
                        cm.setMetadata(metadata);
                        cm.setData(Map.of(KEY, raw));
                        return client.create(cm);
                    }))
                    .block(Duration.ofSeconds(8));
                return;
            } catch (Exception error) {
                boolean conflict = String.valueOf(error.getMessage()).contains("409")
                    || error instanceof org.springframework.dao.OptimisticLockingFailureException;
                if (!conflict || attempt == 4) {
                    throw error;
                }
                current = mergeJobs(loadJobs(), current);
                log.debug("通知 outbox 409 冲突，重读合并后重试（第 {} 次），合并后 {} 条",
                    attempt, current.size());
            }
        }
    }

    private static List<OutboxJob> mergeJobs(List<OutboxJob> existing, List<OutboxJob> incoming) {
        var seen = new HashSet<String>();
        var merged = new ArrayList<OutboxJob>();
        for (OutboxJob job : incoming) {
            if (seen.add(jobKey(job))) {
                merged.add(job);
            }
        }
        for (OutboxJob job : existing) {
            if (seen.add(jobKey(job))) {
                merged.add(job);
            }
        }
        while (merged.size() > MAX_JOBS) {
            merged.remove(0);
        }
        return merged;
    }

    private static String jobKey(OutboxJob job) {
        return job.kind() + "|" + job.reasonType() + "|" + job.to() + "|" + job.username()
            + "|" + job.submitName() + "|" + job.createdAtMillis() + "|" + job.extra();
    }

    private static String serialize(List<OutboxJob> jobs) {
        try {
            return MAPPER.writeValueAsString(jobs);
        } catch (Exception error) {
            throw new IllegalStateException("通知 outbox 序列化失败", error);
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    /**
     * 创建时间以 epoch 毫秒落库（而非 Instant），无 JavaTimeModule 的 ObjectMapper 也能往返（HALO-332）。
     */
    public record OutboxJob(String kind, String reasonType, String to, String username,
                            String submitName, Map<String, Object> attributes, String extra,
                            long createdAtMillis, int attempts) {

        OutboxJob(String kind, String reasonType, String to, String username, String submitName,
            Map<String, Object> attributes, String extra) {
            this(kind, reasonType, to, username, submitName, attributes, extra,
                System.currentTimeMillis(), 0);
        }

        Instant createdAt() {
            return Instant.ofEpochMilli(createdAtMillis);
        }

        OutboxJob withIncreasedAttempts() {
            return new OutboxJob(kind, reasonType, to, username, submitName, attributes, extra,
                createdAtMillis, attempts + 1);
        }
    }
}
