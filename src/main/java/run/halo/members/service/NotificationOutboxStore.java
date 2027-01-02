package run.halo.members.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.ReasonAttributes;
import run.halo.app.notification.UserIdentity;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_OFFLINE;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_REJECT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;

/**
 * 持久化通知 outbox：站内订阅注册、管理员站内通知与邮件投递失败时落库（ConfigMap），
 * 由守护定时任务按周期补发，重启后不丢（HALO-053/195/244/249）。
 *
 * <p>所有 ConfigMap 读写与投递都在独立 boundedElastic worker 上串行执行，
 * 事件循环线程只做入队；409 乐观锁冲突时重新读取并重试。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationOutboxStore {

    public static final String NAME = "plugin-members-notification-outbox";
    private static final String KEY = "jobs";
    private static final int MAX_JOBS = 200;
    private static final int MAX_ATTEMPTS = 20;
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration MAX_AGE = Duration.ofDays(7);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 历史匿名邮箱订阅曾用于成员申请/审核/认领通知，现邮件均由插件直发。
     * 一次性清理这些订阅，避免历史申请人串收他人申请/审核信息（HALO-244）。
     */
    private static final Set<String> LEGACY_ANONYMOUS_MEMBER_REASONS = Set.of(
        ADMIN_MEMBER_SUBMIT, USER_MEMBER_SUBMIT, REVIEW_MEMBER_SUBMIT,
        REVIEW_MEMBER_REJECT, REVIEW_MEMBER_OFFLINE,
        "user-member-apply-code", "user-member-claim-code", "user-member-claim-link");

    private final ReactiveExtensionClient client;
    private final MemberDirectMailService mailService;
    private final NotificationCenter notificationCenter;
    private final Scheduler.Worker writer = Schedulers.boundedElastic().createWorker();
    private volatile boolean closed;

    @PostConstruct
    public void register() {
        // 清理历史无 expression 的匿名订阅，杜绝串收他人申请/审核通知（HALO-244）
        writer.schedule(this::cleanupLegacySubscriptionsBlocking);
        writer.schedule(this::flushBlocking);
    }

    @PreDestroy
    public void unregister() {
        closed = true;
        writer.dispose();
    }

    public void enqueueMail(String reasonType, Map<String, Object> attributes, String to) {
        if (closed || to == null || to.isBlank()) {
            return;
        }
        enqueue(new OutboxJob("mail", reasonType, to, "", "",
            attributes == null ? Map.of() : new HashMap<>(attributes), ""));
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
        writer.schedule(() -> appendAndPersist(job));
    }

    /** 由守护定时任务周期重试持久化 outbox 中未成功的投递。 */
    public void flush() {
        if (closed) {
            return;
        }
        writer.schedule(this::flushBlocking);
    }

    private void appendAndPersist(OutboxJob job) {
        try {
            var jobs = loadJobs();
            jobs.add(job);
            while (jobs.size() > MAX_JOBS) {
                jobs.remove(0);
            }
            saveJobs(jobs);
        } catch (Exception error) {
            log.warn("通知 outbox 入队失败（将 retry）: {}", error.toString());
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
            case "mail" -> mailService.send(job.reasonType(), job.attributes(), job.to());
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
     * 判定是否为需要一次性清理的历史匿名成员订阅（HALO-244）。
     *
     * <p>只清理匿名邮箱订阅者，且 reason 属于成员申请/审核/认领链路；
     * 管理员带 {@code props.adminUsername} 的精确订阅一律保留。</p>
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
        var reason = sub.getSpec().getReason();
        return LEGACY_ANONYMOUS_MEMBER_REASONS.contains(reason.getReasonType())
            && (reason.getExpression() == null
                || !reason.getExpression().contains("props.adminUsername"));
    }

    /** 一次性清理历史匿名订阅，避免旧订阅者串收他人申请/审核属性（HALO-244）。 */
    private void cleanupLegacySubscriptionsBlocking() {
        try {
            var subs = client.list(Subscription.class, sub -> true, null)
                .collectList().block(Duration.ofSeconds(15));
            if (subs == null) {
                return;
            }
            int before = subs.size();
            var stale = subs.stream()
                .filter(NotificationOutboxStore::isLegacyAnonymousMemberSubscription)
                .toList();
            if (stale.isEmpty()) {
                log.info("历史匿名通知订阅清理检查完成（HALO-244）: before={}, deleted=0, after={}",
                    before, before);
                return;
            }
            Long deleted = reactor.core.publisher.Flux.fromIterable(stale)
                .flatMap(client::delete, 4)
                .doOnError(error -> log.warn("清理历史匿名通知订阅失败: {}", error.toString()))
                .onErrorResume(error -> reactor.core.publisher.Flux.empty())
                .count()
                .block(Duration.ofSeconds(20));
            int removed = deleted == null ? 0 : deleted.intValue();
            log.info("历史匿名通知订阅清理完成（HALO-244）: before={}, deleted={}, after={}",
                before, removed, before - removed);
        } catch (Exception error) {
            log.warn("清理历史匿名通知订阅失败: {}", error.toString());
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

    private void saveJobs(List<OutboxJob> jobs) {
        String raw;
        try {
            raw = MAPPER.writeValueAsString(jobs);
        } catch (Exception error) {
            throw new IllegalStateException("通知 outbox 序列化失败", error);
        }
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
            .retryWhen(Retry.backoff(3, Duration.ofMillis(150))
                .filter(error -> String.valueOf(error.getMessage()).contains("409")
                    || error instanceof org.springframework.dao.OptimisticLockingFailureException))
            .block(Duration.ofSeconds(8));
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    public record OutboxJob(String kind, String reasonType, String to, String username,
                            String submitName, Map<String, Object> attributes, String extra,
                            Instant createdAt, int attempts) {

        OutboxJob(String kind, String reasonType, String to, String username, String submitName,
            Map<String, Object> attributes, String extra) {
            this(kind, reasonType, to, username, submitName, attributes, extra, Instant.now(), 0);
        }

        OutboxJob withIncreasedAttempts() {
            return new OutboxJob(kind, reasonType, to, username, submitName, attributes, extra,
                createdAt, attempts + 1);
        }
    }
}
