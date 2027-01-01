package run.halo.members;

import static run.halo.app.extension.ExtensionUtil.notDeleting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import run.halo.app.extension.router.selector.FieldSelector;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.extension.PageRequestImpl;

@Slf4j
@Component
public class CronMemberSubmitReconciler implements Reconciler<Reconciler.Request> {

    static final ZoneId ZONE_ID = ZoneId.of("Asia/Shanghai");

    /** 配置的 Cron 最小执行周期：小于该间隔视为过频，拒绝执行并提示。 */
    static final Duration MIN_INTERVAL = Duration.ofMinutes(5);
    static final int CLEAN_PAGE_SIZE = 200;
    static final int CLEAN_MAX_BATCHES = 10;
    static final int CLEAN_MAX_SCANNED_PAGES = 40;
    static final org.springframework.data.domain.Sort CLEAN_SORT = org.springframework.data.domain.Sort.by(
        org.springframework.data.domain.Sort.Order.asc("metadata.creationTimestamp"),
        org.springframework.data.domain.Sort.Order.asc("metadata.name"));

    private final ExtensionClient client;
    private Clock clock = Clock.systemUTC();

    public CronMemberSubmitReconciler(ExtensionClient client) {
        this.client = client;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Result reconcile(Request request) {
        return client.fetch(CronMemberSubmit.class, request.name())
            .map(this::reconcileTask)
            .orElseGet(Result::doNotRetry);
    }

    private Result reconcileTask(CronMemberSubmit task) {
        if (ExtensionUtil.isDeleted(task)) {
            return Result.doNotRetry();
        }

        var spec = task.getSpec();
        var status = task.getStatus();
        if (spec == null) {
            return Result.doNotRetry();
        }
        if (status == null) {
            status = new CronMemberSubmit.Status();
            task.setStatus(status);
        }

        if (!spec.isEnabled()) {
            if (status.getNextSchedulingTimestamp() != null) {
                status.setNextSchedulingTimestamp(null);
                status.setLastMessage("定时任务已停用");
                client.update(task);
            }
            return Result.doNotRetry();
        }

        String cron = spec.getCron();
        if (cron == null || !CronExpression.isValidExpression(cron)) {
            if (!Objects.equals(status.getLastMessage(), "定时表达式无效")) {
                status.setNextSchedulingTimestamp(null);
                status.setLastMessage("定时表达式无效");
                client.update(task);
            }
            return Result.doNotRetry();
        }

        Instant now = Instant.now(clock);
        Instant reference = status.getLastScheduledTimestamp();
        if (reference == null) {
            reference = task.getMetadata().getCreationTimestamp();
        }
        if (reference == null) {
            reference = now;
        }

        CronExpression expression = CronExpression.parse(cron);
        if (intervalTooShort(expression, now)) {
            String message = "执行周期过短，最小间隔为 " + MIN_INTERVAL.toMinutes() + " 分钟";
            if (!Objects.equals(status.getLastMessage(), message)) {
                status.setNextSchedulingTimestamp(null);
                status.setLastMessage(message);
                client.update(task);
            }
            return Result.doNotRetry();
        }
        ZonedDateTime dueAt = expression.next(reference.atZone(ZONE_ID));
        if (dueAt == null) {
            return Result.doNotRetry();
        }

        if (dueAt.toInstant().isAfter(now)) {
            Instant next = dueAt.toInstant();
            if (!Objects.equals(status.getNextSchedulingTimestamp(), next)) {
                status.setNextSchedulingTimestamp(next);
                status.setLastMessage("等待下次执行");
                client.update(task);
            }
            return requeueAt(now, next);
        }

        CleanResult cleanResult = cleanupExpiredSubmissions(spec, now);
        int cleanedCount = cleanResult.cleaned();
        Instant next = nextExecution(expression, now);
        status.setLastCleanedCount(cleanedCount);
        if (cleanResult.truncated()) {
            // 确实还有可清理记录、或删除持续失败：不推进 lastScheduledTimestamp，
            // 失败按 backoffSeconds 统一档位退避（30s→60s→120s→240s→300s 封顶），
            // 实现与注释一致，避免每 30 秒全量空转（HALO-216/253）
            int previousBackoff = status.getFailureBackoffSeconds() == null
                ? 0 : Math.max(0, status.getFailureBackoffSeconds());
            // 直接使用已存档位作为本轮退避（首次为 30s），再推进到下一档，
            // 实际序列 30→60→120→240→300，不再跳档（HALO-253）
            int backoffSeconds = cleanResult.failed() > 0
                ? (previousBackoff <= 0 ? BACKOFF_LADDER[0] : previousBackoff) : 30;
            int nextBackoff = cleanResult.failed() > 0
                ? backoffSeconds(backoffSeconds) : 0;
            status.setFailureBackoffSeconds(nextBackoff);
            status.setLastMessage("本次清理 " + cleanedCount + " 条过期申请"
                + (cleanResult.failed() > 0 ? "，删除失败 " + cleanResult.failed() + " 条" : "")
                + "，剩余将在稍后继续");
            status.setNextSchedulingTimestamp(Instant.now(clock).plusSeconds(backoffSeconds));
            client.update(task);
            log.info("Cleaned {} expired member submissions, failed {}, retry in {}s",
                cleanedCount, cleanResult.failed(), backoffSeconds);
            return new Result(true, Duration.ofSeconds(backoffSeconds));
        }
        status.setFailureBackoffSeconds(0);
        status.setLastScheduledTimestamp(now);
        status.setNextSchedulingTimestamp(next);
        status.setLastMessage("本次清理 " + cleanedCount + " 条过期申请");
        client.update(task);
        log.info("Cleaned {} expired member submissions, next execution at {}", cleanedCount, next);
        return next == null ? Result.doNotRetry() : requeueAt(now, next);
    }

    /**
     * 走 status 索引分页分批清理（每批 {@value #CLEAN_PAGE_SIZE} 条，批次间短暂退避），
     * 单轮最多 {@value #CLEAN_MAX_BATCHES} 批，超出部分由下一轮继续。
     */
    private CleanResult cleanupExpiredSubmissions(CronMemberSubmit.Spec spec, Instant now) {
        int cleaned = 0;
        int batches = 0;
        int failed = 0;
        int idleFullPages = 0;
        boolean truncated = false;
        for (String status : new String[] {"REJECTED", "PENDING"}) {
            if ("REJECTED".equals(status) && !spec.isCleanupRejected()) {
                continue;
            }
            if ("PENDING".equals(status) && !spec.isCleanupPending()) {
                continue;
            }
            // 删除会让后面的记录补位，所以删到东西时停留在第 1 页继续；整页无可删记录
            // 则翻下一页，避免第一页全是未到期记录时永远扫不到后面的过期记录。
            int pageNum = 1;
            int scannedPages = 0;
            while (true) {
                if (batches >= CLEAN_MAX_BATCHES || scannedPages >= CLEAN_MAX_SCANNED_PAGES) {
                    // 满页但已连续多页无删除且无失败：本次扫描视为完成，推进时间戳回归 cron 节奏；
                    // 只有仍有待删记录或删除持续失败时才标记 truncated 并退避重入（HALO-216）
                    truncated = failed > 0
                        || idleFullPages < 3
                        || batches >= CLEAN_MAX_BATCHES;
                    break;
                }
                var options = ListOptions.builder()
                    .andQuery(notDeleting())
                    .andQuery(Queries.equal("spec.status", status))
                    .build();
                // 按创建时间升序：过期记录（最老）总在前面，避免深页记录迟迟扫不到
                var page = client.listBy(Member.class, options,
                    PageRequestImpl.of(pageNum, CLEAN_PAGE_SIZE, CLEAN_SORT)).getItems();
                int batchCleaned = 0;
                for (Member member : page) {
                    if (member.getMetadata() == null
                        || member.getMetadata().getDeletionTimestamp() != null) {
                        continue;
                    }
                    Instant createdAt = member.getMetadata().getCreationTimestamp();
                    String memberStatus = member.getSpec() == null
                        ? null : member.getSpec().getStatus();
                    if (shouldClean(memberStatus, createdAt, spec, now)) {
                        try {
                            client.delete(member);
                            batchCleaned++;
                        } catch (RuntimeException error) {
                            failed++;
                            log.warn("清理过期成员失败: {}", error.toString());
                        }
                    }
                }
                cleaned += batchCleaned;
                scannedPages++;
                if (batchCleaned > 0) {
                    batches++;
                    idleFullPages = 0;
                } else if (page.size() >= CLEAN_PAGE_SIZE && failed == 0) {
                    idleFullPages++;
                }
                if (page.size() < CLEAN_PAGE_SIZE) {
                    break;
                }
                if (batchCleaned > 0) {
                    pageNum = 1;
                } else {
                    pageNum++;
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    truncated = true;
                    break;
                }
            }
        }
        // 只要本轮有删除失败就必须按退避重入，不能因页不满而提前回归 cron 节奏（HALO-253）
        return new CleanResult(cleaned, truncated || failed > 0, failed);
    }

    private record CleanResult(int cleaned, boolean truncated, int failed) {
    }

    /** 删除失败的退避档位（秒）：30→60→120→240→300 封顶，实现与注释一致（HALO-253）。 */
    static final int[] BACKOFF_LADDER = {30, 60, 120, 240, 300};

    static int backoffSeconds(int previousBackoff) {
        for (int seconds : BACKOFF_LADDER) {
            if (seconds > previousBackoff) {
                return seconds;
            }
        }
        return BACKOFF_LADDER[BACKOFF_LADDER.length - 1];
    }

    static boolean intervalTooShort(CronExpression expression, Instant now) {
        ZonedDateTime first = expression.next(now.atZone(ZONE_ID));
        if (first == null) {
            return false;
        }
        ZonedDateTime second = expression.next(first);
        if (second == null) {
            return false;
        }
        return Duration.between(first, second).compareTo(MIN_INTERVAL) < 0;
    }

    static boolean shouldClean(String status, Instant createdAt, CronMemberSubmit.Spec spec,
        Instant now) {
        if (status == null || createdAt == null || spec == null || now == null) {
            return false;
        }
        if ("REJECTED".equals(status) && spec.isCleanupRejected()) {
            return isOlderThan(createdAt, now, spec.getRejectedRetentionDays());
        }
        if ("PENDING".equals(status) && spec.isCleanupPending()) {
            return isOlderThan(createdAt, now, spec.getPendingRetentionDays());
        }
        return false;
    }

    private static boolean isOlderThan(Instant createdAt, Instant now, int retentionDays) {
        int safeDays = Math.max(1, retentionDays);
        return !createdAt.plus(Duration.ofDays(safeDays)).isAfter(now);
    }

    private static Instant nextExecution(CronExpression expression, Instant now) {
        ZonedDateTime next = expression.next(now.atZone(ZONE_ID));
        return next == null ? null : next.toInstant();
    }

    private static Result requeueAt(Instant now, Instant next) {
        Duration delay = Duration.between(now, next);
        if (delay.isNegative() || delay.isZero()) {
            delay = Duration.ofSeconds(1);
        }
        return new Result(true, delay);
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder.extension(new CronMemberSubmit()).workerCount(1).build();
    }
}
