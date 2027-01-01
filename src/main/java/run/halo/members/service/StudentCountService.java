package run.halo.members.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.members.MemberRemovedEvent;
import run.halo.members.MemberSchoolChangedEvent;
import run.halo.members.service.SettingConfigMember.BasicConfig;
import run.halo.members.service.StudentCountStore.Entry;
import run.halo.members.service.StudentCountStore.Snapshot;
import run.halo.members.service.WebSearchClient.Hit;

/**
 * 覆盖在校生（首页「用户 / 服务人数」）：检索 → AI 提取 → 逐校落盘 → 首屏按校去重累加。
 *
 * <p>口径：</p>
 * <ul>
 *   <li>新成员通过 / 学校变更后延迟几分钟尝试补算；已有数字的学校日常不重复算；</li>
 *   <li>每月指定日把 AI 模式的学校排队重算一次；人工锁定（mode=manual）项永不覆盖；</li>
 *   <li>检索不到或计算失败：<b>保留原有人数与原总数</b>，绝不把原人数清零；</li>
 *   <li>computedAt 只在真正算出新人数时推进，入队 / 标记 RUNNING 不伪造计算时间；</li>
 *   <li>不再依赖插件容器未开启的 {@code @Scheduled}：自带守护调度器兜底巡检，手动触发立即执行。</li>
 * </ul>
 *
 * @since 0.0.52
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StudentCountService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_ERROR_LENGTH = 220;

    private final StudentCountStore store;
    private final WebSearchClient web;
    private final ObjectProvider<AiStudentCountExtractor> extractor;
    private final AffinitySchoolResolver schoolResolver;
    private final SettingConfigMember settingConfigMember;
    private final MemberQueryService memberQueryService;

    /** 正在实际执行计算的学校 key（防同校并发，跨校可并行/互不阻塞）。 */
    private final Set<String> activeSchools = ConcurrentHashMap.newKeySet();
    /** 队列消费循环只跑一个实例；循环内部每次重读最新队列直到没有到期项。 */
    private final AtomicBoolean queueLoopRunning = new AtomicBoolean(false);

    private volatile ScheduledExecutorService scheduler;
    private volatile String lastMonthlyRun = "";
    private volatile Instant lastSchoolReconcileAt = Instant.EPOCH;

    /** 插件容器内自带守护定时器：不依赖宿主 @EnableScheduling，插件热升级随 PreDestroy 销毁。 */
    @PostConstruct
    void startScheduler() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "plugin-members-student-count");
            t.setDaemon(true);
            return t;
        });
        // scheduleWithFixedDelay 的任务一旦抛出未捕获异常就会永久停止，必须整体兜底 try-catch。
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                retryDue();
            } catch (Exception e) {
                log.warn("[student-count] 定时巡检异常: {}", e.toString());
            }
        }, 20, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stopScheduler() {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
    }

    @EventListener(MemberSchoolChangedEvent.class)
    public void onSchoolChanged(MemberSchoolChangedEvent event) {
        String school = schoolResolver.schoolOf(event.getMember());
        run.halo.members.AsyncTaskRegistry.track(settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                Mono<Void> enqueueNew = school.isEmpty()
                    ? Mono.empty()
                    : enqueue(school, Duration.ofMinutes(config.effectiveStudentCountDelayMinutes()));
                if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                    return Mono.empty();
                }
                // 改校后旧学校若已无 APPROVED 成员，立即对账移出，避免总数虚高
                return enqueueNew.then(reconcileStaleSchools());
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null, error -> log.warn("[student-count] 入队失败: {}", error.toString())));
    }

    @EventListener(MemberRemovedEvent.class)
    public void onMemberRemoved(MemberRemovedEvent event) {
        run.halo.members.AsyncTaskRegistry.track(reconcileStaleSchools()
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null, error -> log.warn("[student-count] 删除对账失败: {}", error.toString())));
    }

    /**
     * 与当前 APPROVED 成员的学校集合对账：不在集合内的条目（成员被删/改校留下的旧学校）从
     * 统计中移除，使公开总数与在册成员一致。
     */
    public Mono<Void> reconcileStaleSchools() {
        return memberQueryService.streamMembers("APPROVED", null)
            .map(member -> member.getSpec() == null || member.getSpec().getSchool() == null
                ? "" : StudentCountStore.normalize(member.getSpec().getSchool()))
            .filter(key -> !key.isEmpty())
            .collect(Collectors.toSet())
            .flatMap(approvedSchools -> store.load().flatMap(snapshot -> {
                var deleted = new java.util.HashSet<String>();
                var kept = snapshot.entries().stream()
                    .filter(entry -> {
                        String key = StudentCountStore.normalize(entry.school());
                        if (approvedSchools.contains(key)) {
                            return true;
                        }
                        deleted.add(key);
                        return false;
                    })
                    .toList();
                if (deleted.isEmpty()) {
                    return Mono.empty();
                }
                return store.save(kept, StudentCountStore.sumOf(kept),
                    snapshot.previousTotal(), snapshot.computedAt(), deleted).then();
            }))
            .doOnSuccess(ignored -> lastSchoolReconcileAt = Instant.now())
            .onErrorResume(error -> {
                log.warn("[student-count] 学校集合对账失败: {}", error.toString());
                return Mono.empty();
            });
    }

    /** 定时巡检里低频（10 分钟）对账一次，兜底覆盖不经过事件路径的变更。 */
    private void maybeReconcileStaleSchools() {
        var now = Instant.now();
        if (Duration.between(lastSchoolReconcileAt, now).toMinutes() < 10) {
            return;
        }
        lastSchoolReconcileAt = now;
        run.halo.members.AsyncTaskRegistry.track(settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isStudentCountEnabled()) {
                    return Mono.empty();
                }
                return reconcileStaleSchools();
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null, error -> log.warn("[student-count] 周期对账失败: {}", error.toString())));
    }

    /** 已有数字的学校不重复入队；人工锁定项永远跳过。 */
    public Mono<Void> enqueue(String school, Duration delay) {
        var key = StudentCountStore.normalize(school);
        if (key.isEmpty()) {
            return Mono.empty();
        }
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var found = findEntry(entries, key);
            if (found != null && ("manual".equals(found.mode()) || found.count() > 0
                || "NEEDS_MANUAL".equals(found.status()))) {
                return Mono.empty();
            }
            var due = Instant.now().plus(delay == null ? Duration.ofMinutes(5) : delay);
            Entry pending;
            if (found == null) {
                pending = new Entry(school, 0, "ai", "PENDING", "", "", "",
                    false, "", 0, due.toString(), Instant.now().toString(), "");
            } else {
                pending = new Entry(found.school(), found.count(), found.mode(), "PENDING",
                    found.sourceTitle(), found.sourceUrl(), found.sourceDate(),
                    found.estimated(), found.basis(), found.attempts(),
                    due.toString(), Instant.now().toString(), "");
            }
            replaceInList(entries, pending);
            return store.save(entries, StudentCountStore.sumOf(entries),
                snapshot.previousTotal(), snapshot.computedAt()).then();
        });
    }

    /** 定时/巡检入口：检查开关 → 月度排队 → 立即唤醒队列消费。 */
    public void retryDue() {
        maybeReconcileStaleSchools();
        kickQueue();
    }

    /** 异步唤醒队列消费（非阻塞返回，后台立即逐校连续执行到期任务）。 */
    public void kickQueue() {
        run.halo.members.AsyncTaskRegistry.track(Mono.defer(() -> settingConfigMember.getBasicConfig()
                .flatMap(config -> {
                    if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                        return Mono.empty();
                    }
                    return maybeMonthlyEnqueue(config).then(drainQueue());
                }))
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null, error -> log.warn("[student-count] 队列巡检失败: {}", error.toString())));
    }

    /** 队列循环：每次重读最新快照取下一所到期学校，直到无到期任务，避免每分钟只跑一所的慢速瓶颈。 */
    private Mono<Void> drainQueue() {
        if (!queueLoopRunning.compareAndSet(false, true)) {
            return Mono.empty();
        }
        return Flux.range(0, 500)
            .concatMap(i -> runNextDueSchool())
            .takeWhile(Boolean::booleanValue)
            .then()
            .timeout(Duration.ofMinutes(30))
            .onErrorResume(error -> {
                log.warn("[student-count] 队列消费中断: {}", error.toString());
                return Mono.empty();
            })
            .doFinally(signal -> queueLoopRunning.set(false));
    }

    private Mono<Boolean> runNextDueSchool() {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                    return Mono.just(Boolean.FALSE);
                }
                return store.load().flatMap(snapshot -> {
                    var now = Instant.now();
                    var due = snapshot.entries().stream()
                        .filter(e -> "ai".equals(e.mode()))
                        .filter(e -> "PENDING".equals(e.status()) || "FAILED".equals(e.status()))
                        .filter(e -> isDue(e.nextRunAt(), now))
                        .filter(e -> !activeSchools.contains(StudentCountStore.normalize(e.school())))
                        .findFirst().orElse(null);
                    if (due == null) {
                        return Mono.just(Boolean.FALSE);
                    }
                    String key = StudentCountStore.normalize(due.school());
                    if (!activeSchools.add(key)) {
                        return Mono.just(Boolean.TRUE);
                    }
                    return runOne(snapshot, due, config)
                        .thenReturn(Boolean.TRUE)
                        .onErrorResume(err -> {
                            log.warn("[student-count] 单校执行异常 {}: {}", due.school(), err);
                            return Mono.just(Boolean.TRUE);
                        })
                        .doFinally(sig -> activeSchools.remove(key))
                        .subscribeOn(Schedulers.boundedElastic());
                });
            })
            .onErrorResume(err -> {
                log.warn("[student-count] 读取到期任务失败: {}", err.toString());
                return Mono.just(Boolean.FALSE);
            });
    }

    private Mono<Void> maybeMonthlyEnqueue(BasicConfig config) {
        var now = ZonedDateTime.now(ZONE);
        var stamp = now.getYear() + "-" + now.getMonthValue();
        if (stamp.equals(lastMonthlyRun) || now.getDayOfMonth() < config.effectiveStudentCountMonthlyDay()) {
            return Mono.empty();
        }
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var due = Instant.now().toString();
            boolean changed = false;
            for (int i = 0; i < entries.size(); i++) {
                var e = entries.get(i);
                if (!"ai".equals(e.mode()) || e.count() <= 0) {
                    continue;
                }
                entries.set(i, new Entry(e.school(), e.count(), e.mode(), "PENDING",
                    e.sourceTitle(), e.sourceUrl(), e.sourceDate(), e.estimated(), e.basis(),
                    e.attempts(), due, Instant.now().toString(), ""));
                changed = true;
            }
            if (!changed) {
                lastMonthlyRun = stamp;
                return Mono.empty();
            }
            return store.save(entries, StudentCountStore.sumOf(entries),
                    snapshot.previousTotal(), snapshot.computedAt())
                .then(Mono.fromRunnable(() -> lastMonthlyRun = stamp));
        });
    }

    /** 管理员：单校立即重算（同步跑完返回真实结果；不受其它学校在后台重算的阻塞）。 */
    public Mono<Map<String, Object>> refreshNow(String member, String schoolIn) {
        return schoolResolver.schoolOfMember(member)
            .map(found -> found.isEmpty() ? (schoolIn == null ? "" : schoolIn.trim()) : found)
            .flatMap(school -> {
                if (school.isEmpty()) {
                    return Mono.just(result("", false, "not-found", "找不到该成员的学校"));
                }
                return settingConfigMember.getBasicConfig().flatMap(config -> {
                    if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                        return Mono.just(result(school, false, "disabled",
                            "在校生统计未开启，或 AI 计算已关闭（当前只保留人工填写）"));
                    }
                    String key = StudentCountStore.normalize(school);
                    return forceEnqueue(school)
                        .then(Mono.defer(() -> {
                            if (!activeSchools.add(key)) {
                                return Mono.just(result(school, false, "RUNNING",
                                    "该学校正在计算中，请稍候再试"));
                            }
                            return store.load().flatMap(snapshot -> {
                                Entry entry = findEntry(snapshot.entries(), key);
                                if (entry == null) {
                                    return Mono.just(result(school, false, "not-found", "入队失败"));
                                }
                                return runOne(snapshot, entry, config)
                                    .then(buildResultAfterRun(school));
                            }).doFinally(sig -> activeSchools.remove(key));
                        }))
                        .subscribeOn(Schedulers.boundedElastic());
                });
            })
            .onErrorResume(error -> Mono.just(result(schoolIn == null ? "" : schoolIn, false,
                "FAILED", "计算异常：" + shorten(error.toString()))));
    }

    /** 管理员：全部排队并立即唤醒后台连续执行（不再只排队不执行）。 */
    public Mono<Map<String, Object>> refreshAll() {
        return settingConfigMember.getBasicConfig().flatMap(config -> {
            if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                var map = new LinkedHashMap<String, Object>();
                map.put("school", "");
                map.put("accepted", false);
                map.put("status", "disabled");
                map.put("message", "在校生统计未开启，或 AI 计算已关闭");
                map.put("queued", 0);
                return Mono.just(map);
            }
            return store.load().flatMap(snapshot -> {
                var entries = new ArrayList<>(snapshot.entries());
                var due = Instant.now().toString();
                int queued = 0;
                for (int i = 0; i < entries.size(); i++) {
                    var e = entries.get(i);
                    if (!"ai".equals(e.mode())) {
                        continue;
                    }
                    entries.set(i, new Entry(e.school(), e.count(), e.mode(), "PENDING",
                        e.sourceTitle(), e.sourceUrl(), e.sourceDate(), e.estimated(), e.basis(),
                        e.attempts(), due, Instant.now().toString(), ""));
                    queued++;
                }
                if (queued == 0) {
                    var map = new LinkedHashMap<String, Object>();
                    map.put("school", "");
                    map.put("accepted", false);
                    map.put("status", "empty");
                    map.put("message", "没有可重算的 AI 学校（人工填写项不会被覆盖）");
                    map.put("queued", 0);
                    return Mono.just(map);
                }
                final int totalQueued = queued;
                return store.save(entries, StudentCountStore.sumOf(entries),
                        snapshot.previousTotal(), snapshot.computedAt())
                    .map(snap -> {
                        kickQueue();
                        var map = new LinkedHashMap<String, Object>();
                        map.put("school", "");
                        map.put("accepted", true);
                        map.put("status", "QUEUED");
                        map.put("queued", totalQueued);
                        map.put("message", "已开始重算 " + totalQueued
                            + " 所学校，后台连续执行中，稍后自动更新");
                        return map;
                    });
            });
        });
    }

    private Mono<Map<String, Object>> buildResultAfterRun(String school) {
        return Mono.defer(store::load).map(snap -> {
            Entry after = findEntry(snap.entries(), StudentCountStore.normalize(school));
            if (after == null) {
                return result(school, false, "not-found", "未找到该学校记录");
            }
            long total = StudentCountStore.sumOf(snap.entries());
            String msg;
            boolean ok;
            if (after.count() > 0 && ("DONE".equals(after.status()) || "ESTIMATED".equals(after.status()))) {
                ok = true;
                msg = "已计算 " + after.count() + " 人（"
                    + ("ESTIMATED".equals(after.status()) ? "有依据估算" : "原文数据") + "）"
                    + "，当前服务人数合计 " + total;
            } else if ("NEEDS_MANUAL".equals(after.status())) {
                ok = false;
                msg = "未检索到可引用数据"
                    + (after.count() > 0 ? "，已保留原人数 " + after.count() : "，请人工填写")
                    + "，当前服务人数合计 " + total;
            } else if ("FAILED".equals(after.status())) {
                ok = false;
                msg = "计算失败：" + (after.error() == null || after.error().isBlank() ? "未知错误" : after.error())
                    + (after.count() > 0 ? "（已保留原人数 " + after.count() + "）" : "")
                    + "，当前服务人数合计 " + total;
            } else {
                ok = after.count() > 0;
                msg = "完成，当前人数 " + after.count() + "，服务人数合计 " + total;
            }
            return result(school, ok, after.status(), msg);
        });
    }

    private Mono<Void> forceEnqueue(String school) {
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var key = StudentCountStore.normalize(school);
            var found = findEntry(entries, key);
            var entry = new Entry(school, found == null ? 0 : found.count(),
                found == null ? "ai" : found.mode(), "PENDING",
                found == null ? "" : found.sourceTitle(), found == null ? "" : found.sourceUrl(),
                found == null ? "" : found.sourceDate(), found != null && found.estimated(),
                found == null ? "" : found.basis(), found == null ? 0 : found.attempts(),
                Instant.now().toString(), Instant.now().toString(), "");
            replaceInList(entries, entry);
            return store.save(entries, StudentCountStore.sumOf(entries),
                snapshot.previousTotal(), snapshot.computedAt()).then();
        });
    }

    /** 跑一所学校：联网检索 → 抓正文 → AI 提取 → 落盘。总体超时保护，保证 activeSchools 必释放。 */
    private Mono<Void> runOne(Snapshot snapshot, Entry entry, BasicConfig config) {
        var extractorService = extractor.getIfAvailable();
        if (extractorService == null) {
            return fail(config, entry, "AI Foundation 未启用");
        }
        var started = new Entry(entry.school(), entry.count(), entry.mode(), "RUNNING",
            entry.sourceTitle(), entry.sourceUrl(), entry.sourceDate(), entry.estimated(),
            entry.basis(), entry.attempts() + 1, "", Instant.now().toString(), "");

        var markRunning = Mono.defer(store::load).flatMap(current -> {
            var entries = new ArrayList<>(current.entries());
            replaceInList(entries, started);
            return store.save(entries, StudentCountStore.sumOf(entries),
                current.previousTotal(), current.computedAt());
        }).then();

        var queries = List.of(
            entry.school() + " 在校生 人数",
            entry.school() + " 学校简介 在校学生");

        return markRunning
            .then(Mono.defer(() -> web.search(queries.get(0))))
            .flatMap(hits -> hits.size() < 4
                ? Mono.defer(() -> web.search(queries.get(1)))
                    .map(more -> WebSearchClient.mergeHits(hits, more))
                    .onErrorReturn(hits)
                : Mono.just(hits))
            .flatMap(hits -> {
                if (hits.isEmpty()) {
                    return Mono.just(new AiStudentCountExtractor.Extraction(null, "", "", "",
                        false, "未检索到可引用数据"));
                }
                return collectEvidence(hits, entry.school()).flatMap(evidence ->
                    extractorService.extract(entry.school(), evidence,
                        hits.stream().map(Hit::url).toList()));
            })
            .flatMap(extracted -> {
                if (!extracted.found()) {
                    String basis = extracted.basis().isEmpty() ? "未检索到可引用数据" : extracted.basis();
                    var done = new Entry(started.school(), entry.count(), started.mode(),
                        "NEEDS_MANUAL",
                        entry.count() > 0 ? started.sourceTitle() : "",
                        entry.count() > 0 ? started.sourceUrl() : "",
                        entry.count() > 0 ? started.sourceDate() : "",
                        entry.count() > 0 && started.estimated(), basis,
                        started.attempts(), "", Instant.now().toString(), "");
                    return commitWhenUnchanged(done, false);
                }
                var done = new Entry(started.school(), extracted.count(), started.mode(),
                    extracted.estimated() ? "ESTIMATED" : "DONE",
                    extracted.sourceTitle(), extracted.sourceUrl(), extracted.sourceDate(),
                    extracted.estimated(), extracted.basis(), started.attempts(), "",
                    Instant.now().toString(), "");
                return commitWhenUnchanged(done, true);
            })
            .timeout(Duration.ofSeconds(110))
            .onErrorResume(error -> fail(config, started, shorten(error.toString())));
    }

    /** 取前 4 条结果的标题/摘要 + 最多 4 个非聚合页面的正文片段（并发 3 路，缩短等待）。 */
    private Mono<String> collectEvidence(List<Hit> hits, String school) {
        var builder = new StringBuilder();
        for (int i = 0; i < Math.min(4, hits.size()); i++) {
            var hit = hits.get(i);
            builder.append("标题：").append(hit.title()).append('\n')
                .append("链接：").append(hit.url()).append('\n')
                .append("摘要：").append(hit.snippet()).append('\n');
        }
        var fetchable = hits.stream()
            .map(Hit::url)
            .filter(web::isAllowedUrl)
            .filter(u -> {
                String lower = u.toLowerCase();
                return !lower.contains("zhidao.baidu.com") && !lower.contains("video")
                    && !lower.contains("bilibili.com") && !lower.contains("douyin.com");
            })
            .limit(4)
            .toList();
        if (fetchable.isEmpty()) {
            return Mono.just(builder.toString());
        }
        return Flux.fromIterable(fetchable)
            .flatMap(url -> web.fetchExcerpt(url, school)
                .timeout(Duration.ofSeconds(10))
                .map(text -> text.isEmpty() ? "" : "\n正文：\n链接：" + url + "\n" + text + "\n")
                .onErrorReturn(""), 3)
            .collectList()
            .map(parts -> {
                for (String part : parts) {
                    if (!part.isEmpty()) {
                        builder.append(part);
                    }
                }
                return builder.toString();
            });
    }

    /** 只在当前记录仍是 RUNNING 时提交，避免覆盖管理员中途手工改数。 */
    private Mono<Void> commitWhenUnchanged(Entry done, boolean touchComputedAt) {
        return Mono.defer(store::load).flatMap(current -> {
            var entries = new ArrayList<>(current.entries());
            var now = findEntry(entries, StudentCountStore.normalize(done.school()));
            if (now == null || !"RUNNING".equals(now.status())) {
                return Mono.empty();
            }
            replaceInList(entries, done);
            long total = StudentCountStore.sumOf(entries);
            long previous = total != current.total() ? current.total() : current.previousTotal();
            String computedAt = touchComputedAt && done.count() > 0
                ? Instant.now().toString() : current.computedAt();
            return store.save(entries, total, previous, computedAt).then();
        });
    }

    /** 失败保留原有人数、来源与当前总数，只更新状态、失败原因和下次重试时间。 */
    private Mono<Void> fail(BasicConfig config, Entry failedBase, String reason) {
        return Mono.defer(store::load).flatMap(current -> {
            var entries = new ArrayList<>(current.entries());
            String key = StudentCountStore.normalize(failedBase.school());
            Entry live = findEntry(entries, key);
            if (live != null && !"RUNNING".equals(live.status()) && !"PENDING".equals(live.status())) {
                return Mono.empty();
            }
            var base = live != null ? live : failedBase;
            var failed = new Entry(base.school(), base.count(), base.mode(), "FAILED",
                base.sourceTitle(), base.sourceUrl(), base.sourceDate(), base.estimated(),
                base.basis(), Math.max(failedBase.attempts(), base.attempts()),
                nextRetryAt(config).toString(), Instant.now().toString(), shorten(reason));
            replaceInList(entries, failed);
            long total = StudentCountStore.sumOf(entries);
            return store.save(entries, total, current.previousTotal(), current.computedAt()).then();
        });
    }

    private static void replaceInList(List<Entry> entries, Entry replacement) {
        String key = StudentCountStore.normalize(replacement.school());
        for (int i = 0; i < entries.size(); i++) {
            if (key.equals(StudentCountStore.normalize(entries.get(i).school()))) {
                entries.set(i, replacement);
                return;
            }
        }
        entries.add(replacement);
    }

    private static Entry findEntry(List<Entry> entries, String normalizedKey) {
        return entries.stream()
            .filter(e -> normalizedKey.equals(StudentCountStore.normalize(e.school())))
            .findFirst().orElse(null);
    }

    private Instant nextRetryAt(BasicConfig config) {
        var now = ZonedDateTime.now(ZONE);
        var next = now.withHour(config.effectiveStudentCountRetryHour())
            .withMinute(config.effectiveStudentCountRetryMinute())
            .withSecond(0).withNano(0);
        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }
        return next.toInstant();
    }

    /** 只接受 http/https 绝对链接，防止 javascript: 等危险 scheme 写进快照后被后台/前台渲染成可点击链接。 */
    static boolean isHttpUrl(String value) {
        if (value == null) {
            return false;
        }
        try {
            var uri = java.net.URI.create(value.trim());
            var scheme = uri.getScheme();
            return scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                && uri.getHost() != null && !uri.getHost().isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /** 管理员手工改数：mode=manual 锁定；mode=ai 则保留当前值并允许后续重算。 */
    public Mono<Map<String, Object>> update(String school, int count, String mode,
                                            String title, String url, String date) {
        var key = StudentCountStore.normalize(school);
        if (key.isEmpty()) {
            return Mono.just(result(school, false, "invalid", "学校名不能为空"));
        }
        if (count < 0 || count > 200_000) {
            return Mono.just(result(school, false, "invalid", "人数需在 0 到 20 万之间"));
        }
        var sourceUrl = url == null ? "" : url.trim();
        if (!sourceUrl.isEmpty() && !isHttpUrl(sourceUrl)) {
            return Mono.just(result(school, false, "invalid", "来源链接只支持 http/https 链接"));
        }
        var safeMode = "ai".equals(mode) ? "ai" : "manual";
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var found = findEntry(entries, key);
            var status = count > 0 ? "DONE" : "NEEDS_MANUAL";
            var entry = new Entry(found == null ? school : found.school(), count, safeMode, status,
                title == null ? "" : title.trim(), sourceUrl,
                date == null ? "" : date.trim(), false, "", 0, "", Instant.now().toString(), "");
            replaceInList(entries, entry);
            long total = StudentCountStore.sumOf(entries);
            long previous = total != snapshot.total() ? snapshot.total() : snapshot.previousTotal();
            String computedAt = count > 0 ? Instant.now().toString() : snapshot.computedAt();
            return store.save(entries, total, previous, computedAt)
                .then(Mono.just(result(school, true, status,
                    safeMode.equals("manual") ? "已保存，AI 不会再覆盖这所学校"
                        : "已保存，AI 模式会在下个计算周期更新")));
        });
    }

    /** 公开首屏数据：只给展示需要的字段，不放 error / attempts 等后台信息。 */
    public Mono<Map<String, Object>> stats() {
        return store.load().map(snapshot -> {
            var map = new LinkedHashMap<String, Object>();
            map.put("total", snapshot.total());
            map.put("previousTotal", snapshot.previousTotal());
            map.put("computedAt", snapshot.computedAt());
            var items = new ArrayList<Map<String, Object>>();
            for (var entry : snapshot.entries()) {
                if (entry.count() <= 0) {
                    continue;
                }
                var one = new LinkedHashMap<String, Object>();
                one.put("school", entry.school());
                one.put("count", entry.count());
                one.put("mode", entry.mode());
                one.put("sourceTitle", entry.sourceTitle());
                one.put("sourceUrl", entry.sourceUrl());
                one.put("sourceDate", entry.sourceDate());
                one.put("estimated", entry.estimated());
                items.add(one);
            }
            map.put("schoolCount", items.size());
            map.put("items", items);
            return map;
        });
    }

    /** 后台任务表：含当前首屏总人数、上次成功计算时间、失败原因与下次重试。 */
    public Mono<Map<String, Object>> tasks() {
        return settingConfigMember.getBasicConfig().flatMap(config ->
            store.load().map(snapshot -> {
                var map = new LinkedHashMap<String, Object>();
                map.put("enabled", config.isStudentCountEnabled());
                map.put("aiEnabled", config.isStudentCountAiEnabled());
                map.put("total", snapshot.total());
                map.put("previousTotal", snapshot.previousTotal());
                map.put("computedAt", snapshot.computedAt());
                map.put("retryAt", String.format("%02d:%02d",
                    config.effectiveStudentCountRetryHour(),
                    config.effectiveStudentCountRetryMinute()));
                int pending = 0, running = 0, done = 0, failed = 0, manualNeeded = 0;
                var items = new ArrayList<Map<String, Object>>();
                for (var entry : snapshot.entries()) {
                    switch (entry.status()) {
                        case "PENDING" -> pending++;
                        case "RUNNING" -> running++;
                        case "NEEDS_MANUAL" -> manualNeeded++;
                        case "FAILED" -> failed++;
                        default -> done++;
                    }
                    items.add(entry.toMap());
                }
                var counts = new LinkedHashMap<String, Object>();
                counts.put("pending", pending);
                counts.put("running", running);
                counts.put("done", done);
                counts.put("failed", failed);
                counts.put("manualNeeded", manualNeeded);
                map.put("counts", counts);
                map.put("items", items);
                return map;
            }));
    }

    private static Map<String, Object> result(String school, boolean accepted,
                                              String status, String message) {
        var map = new LinkedHashMap<String, Object>();
        map.put("school", school == null ? "" : school);
        map.put("accepted", accepted);
        map.put("status", status);
        map.put("message", message == null ? "" : message);
        return map;
    }

    private static String shorten(String message) {
        if (message == null) {
            return "";
        }
        return message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) : message;
    }

    private static boolean isDue(String nextRunAt, Instant now) {
        if (nextRunAt == null || nextRunAt.isEmpty()) {
            return true;
        }
        try {
            return !Instant.parse(nextRunAt).isAfter(now);
        } catch (DateTimeException e) {
            return true;
        }
    }
}
