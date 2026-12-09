package run.halo.members.service;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.members.MemberSchoolChangedEvent;
import run.halo.members.service.SettingConfigMember.BasicConfig;
import run.halo.members.service.StudentCountStore.Entry;
import run.halo.members.service.StudentCountStore.Snapshot;
import run.halo.members.service.WebSearchClient.Hit;

/**
 * 覆盖在校生：检索 → AI 提取 → 逐校落盘 → 首屏去重累加。
 *
 * <p>口径（用户 2026-11-18 定）：</p>
 * <ul>
 *   <li>新成员通过 / 学校变更后第 5 分钟算一次；已有数字的学校不再重复算；</li>
 *   <li>每月 1 日把 AI 模式的学校排队重算一次；人工填写的永不覆盖；</li>
 *   <li>检索不到可引用数据就标 NEEDS_MANUAL 转人工，绝不编数；</li>
 *   <li>失败（AI 不可用 / 调用异常）按每日重试时间重试；</li>
 *   <li>总数只在真正算出新值时推进，previousTotal 留给前台做「上次 → 本次」动画。</li>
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

    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 每月只排队一次：记录上次排队月份，避免一分钟一次的巡检重复入队。 */
    private volatile String lastMonthlyRun = "";

    @EventListener(MemberSchoolChangedEvent.class)
    public void onSchoolChanged(MemberSchoolChangedEvent event) {
        String school = schoolResolver.schoolOf(event.getMember());
        if (school.isEmpty()) {
            return;
        }
        settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                    return Mono.empty();
                }
                return enqueue(school, Duration.ofMinutes(config.effectiveStudentCountDelayMinutes()));
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null, error -> log.warn("[student-count] 入队失败: {}", error.toString()));
    }

    /** 已有数字的学校不重复入队；人工锁定项永远跳过。 */
    public Mono<Void> enqueue(String school, Duration delay) {
        var key = StudentCountStore.normalize(school);
        if (key.isEmpty()) {
            return Mono.empty();
        }
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var found = entries.stream()
                .filter(e -> key.equals(StudentCountStore.normalize(e.school())))
                .findFirst().orElse(null);
            if (found != null && ("manual".equals(found.mode()) || found.count() > 0
                || "NEEDS_MANUAL".equals(found.status()))) {
                return Mono.empty();
            }
            var due = Instant.now().plus(delay == null ? Duration.ofMinutes(5) : delay);
            if (found == null) {
                entries.add(new Entry(school, 0, "ai", "PENDING", "", "", "", false, "",
                    0, due.toString(), Instant.now().toString(), ""));
            } else {
                entries.set(entries.indexOf(found),
                    new Entry(found.school(), found.count(), found.mode(), "PENDING",
                        found.sourceTitle(), found.sourceUrl(), found.sourceDate(),
                        found.estimated(), found.basis(), found.attempts(),
                        due.toString(), Instant.now().toString(), ""));
            }
            return store.save(entries, snapshot.total(), snapshot.previousTotal()).then();
        }).then();
    }

    /** 巡检：每月排队 + 跑一条到期的任务；一次只跑一所，避免把模型打爆。 */
    @Scheduled(fixedDelay = 60_000)
    public void retryDue() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                    return Mono.empty();
                }
                return maybeMonthlyEnqueue(config)
                    .then(store.load())
                    .flatMap(snapshot -> {
                        var now = Instant.now();
                        var due = snapshot.entries().stream()
                            .filter(e -> "ai".equals(e.mode()))
                            .filter(e -> "PENDING".equals(e.status()) || "FAILED".equals(e.status()))
                            .filter(e -> isDue(e.nextRunAt(), now))
                            .findFirst().orElse(null);
                        return due == null ? Mono.empty() : runOne(snapshot, due, config);
                    });
            })
            .subscribeOn(Schedulers.boundedElastic())
            .doFinally(signal -> running.set(false))
            .subscribe(null, error -> log.warn("[student-count] 巡检失败: {}", error.toString()));
    }

    private Mono<Void> maybeMonthlyEnqueue(BasicConfig config) {
        var now = ZonedDateTime.now(ZONE);
        var stamp = now.getYear() + "-" + now.getMonthValue();
        if (stamp.equals(lastMonthlyRun) || now.getDayOfMonth() < config.effectiveStudentCountMonthlyDay()) {
            return Mono.empty();
        }
        lastMonthlyRun = stamp;
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var due = Instant.now().plusSeconds(5);
            boolean changed = false;
            for (int i = 0; i < entries.size(); i++) {
                var e = entries.get(i);
                if (!"ai".equals(e.mode()) || e.count() <= 0) {
                    continue;
                }
                entries.set(i, new Entry(e.school(), e.count(), e.mode(), "PENDING",
                    e.sourceTitle(), e.sourceUrl(), e.sourceDate(), e.estimated(), e.basis(),
                    e.attempts(), due.toString(), Instant.now().toString(), ""));
                changed = true;
            }
            return changed ? store.save(entries, snapshot.total(), snapshot.previousTotal()).then()
                : Mono.empty();
        });
    }

    /** 管理员：单人 / 单校立即重算。强制入队，即使已有数字。 */
    public Mono<Map<String, Object>> refreshNow(String member, String schoolIn) {
        if (!running.compareAndSet(false, true)) {
            return Mono.just(result(schoolIn, false, "RUNNING", "已有计算任务在跑，请稍后再试"));
        }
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
                    return forceEnqueue(school)
                        .then(store.load())
                        .flatMap(snapshot -> {
                            var entry = snapshot.entries().stream()
                                .filter(e -> StudentCountStore.normalize(e.school())
                                    .equals(StudentCountStore.normalize(school)))
                                .findFirst().orElse(null);
                            return entry == null
                                ? Mono.just(result(school, false, "not-found", "入队失败"))
                                : runOne(snapshot, entry, config)
                                    .then(store.load())
                                    .map(snap -> {
                                        var after = snap.entries().stream()
                                            .filter(e -> StudentCountStore.normalize(e.school())
                                                .equals(StudentCountStore.normalize(school)))
                                            .findFirst().orElse(entry);
                                        var message = after.count() > 0
                                            ? "已计算 " + after.count() + " 人（"
                                                + ("ESTIMATED".equals(after.status()) ? "有依据估算" : "原文数据")
                                                + "）"
                                            : ("NEEDS_MANUAL".equals(after.status())
                                                ? "未检索到可引用数据，请人工填写" : "计算失败：" + after.error());
                                        return result(school, true, after.status(), message);
                                    });
                        });
                });
            })
            .onErrorResume(error -> Mono.just(result(schoolIn, false, "FAILED", error.toString())))
            .doFinally(signal -> running.set(false));
    }

    /** 管理员：全部排队。AI 模式才排队，人工项不动；后台任务表显示进度。 */
    public Mono<Map<String, Object>> refreshAll() {
        return settingConfigMember.getBasicConfig().flatMap(config -> {
            if (!config.isStudentCountEnabled() || !config.isStudentCountAiEnabled()) {
                return Mono.just(Map.of("accepted", 0,
                    "message", "在校生统计未开启，或 AI 计算已关闭"));
            }
            return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var due = Instant.now().plusSeconds(5);
            final int accepted;
            int queued = 0;
            for (int i = 0; i < entries.size(); i++) {
                var e = entries.get(i);
                if (!"ai".equals(e.mode())) {
                    continue;
                }
                entries.set(i, new Entry(e.school(), e.count(), e.mode(), "PENDING",
                    e.sourceTitle(), e.sourceUrl(), e.sourceDate(), e.estimated(), e.basis(),
                    e.attempts(), due.toString(), Instant.now().toString(), ""));
                queued++;
            }
            accepted = queued;
            if (accepted == 0) {
                return Mono.just(Map.of("accepted", 0,
                    "message", "没有可重算的学校（人工填写项不会被覆盖）"));
            }
                return store.save(entries, snapshot.total(), snapshot.previousTotal())
                    .map(snap -> Map.<String, Object>of("accepted", accepted,
                        "message", "已排队 " + accepted + " 所学校，可在任务表看进度"));
            });
        });
    }

    private Mono<Void> forceEnqueue(String school) {
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var key = StudentCountStore.normalize(school);
            var found = entries.stream()
                .filter(e -> key.equals(StudentCountStore.normalize(e.school())))
                .findFirst().orElse(null);
            var entry = new Entry(school, found == null ? 0 : found.count(), "ai", "PENDING",
                found == null ? "" : found.sourceTitle(), found == null ? "" : found.sourceUrl(),
                found == null ? "" : found.sourceDate(), found != null && found.estimated(),
                found == null ? "" : found.basis(), found == null ? 0 : found.attempts(),
                Instant.now().toString(), Instant.now().toString(), "");
            if (found == null) {
                entries.add(entry);
            } else {
                entries.set(entries.indexOf(found), entry);
            }
            return store.save(entries, snapshot.total(), snapshot.previousTotal()).then();
        }).then();
    }

    /** 跑一条：联网检索 → 抓正文 → AI 提取 → 落盘。 */
    private Mono<Void> runOne(Snapshot snapshot, Entry entry, BasicConfig config) {
        var extractorService = extractor.getIfAvailable();
        if (extractorService == null) {
            return fail(snapshot, entry, config, "AI Foundation 未启用");
        }
        var started = new Entry(entry.school(), entry.count(), entry.mode(), "RUNNING",
            entry.sourceTitle(), entry.sourceUrl(), entry.sourceDate(), entry.estimated(),
            entry.basis(), entry.attempts() + 1, "", Instant.now().toString(), "");
        var runningSnapshot = replace(snapshot, started);

        // 必须先把 RUNNING 落盘：commitWhenUnchanged 只认库里的 RUNNING，
        // 只在内存里改快照会让成功结果被当成「管理员已改动」而全部丢弃。
        var markRunning = store.save(runningSnapshot.entries(), runningSnapshot.total(),
            runningSnapshot.previousTotal()).then();

        var queries = List.of(
            entry.school() + " 在校生 人数",
            entry.school() + " 学校简介 现有在校学生",
            entry.school() + " 招生简章 在校生");

        return markRunning
            .then(Mono.defer(() -> web.search(queries.get(0))))
            .flatMap(hits -> {
                if (hits.isEmpty()) {
                    return web.search(queries.get(1));
                }
                return Mono.just(hits);
            })
            .flatMap(hits -> {
                if (hits.isEmpty()) {
                    return web.search(queries.get(2));
                }
                return Mono.just(hits);
            })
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
                    var done = started.with("NEEDS_MANUAL", 0, "", "", "", false,
                        extracted.basis().isEmpty() ? "未检索到可引用数据" : extracted.basis(),
                        started.attempts(), null, "");
                    return commitWhenUnchanged(done);
                }
                var done = started.with(extracted.estimated() ? "ESTIMATED" : "DONE",
                    extracted.count(), extracted.sourceTitle(), extracted.sourceUrl(),
                    extracted.sourceDate(), extracted.estimated(), extracted.basis(),
                    started.attempts(), null, "");
                return commitWhenUnchanged(done);
            })
            .onErrorResume(error -> fail(snapshot, entry, config, shorten(error.toString())));
    }

    /** 取前 4 条结果的摘要 + 其中 3 个官网/政府/公众号页面的正文片段。 */
    private Mono<String> collectEvidence(List<Hit> hits, String school) {
        var builder = new StringBuilder();
        for (int i = 0; i < Math.min(4, hits.size()); i++) {
            var hit = hits.get(i);
            builder.append("标题：").append(hit.title()).append('\n')
                .append("链接：").append(hit.url()).append('\n')
                .append("摘要：").append(hit.snippet()).append('\n');
        }
        var fetchable = hits.stream()
            .filter(h -> h.url().contains("edu.cn") || h.url().contains("gov.cn")
                || h.url().contains("mp.weixin.qq.com") || h.url().contains("wfu.edu.cn"))
            .limit(3)
            .toList();
        return Mono.just(fetchable)
            .flatMapMany(flux -> reactor.core.publisher.Flux.fromIterable(flux))
            .concatMap(hit -> web.fetchExcerpt(hit.url(), school)
                .map(text -> {
                    if (text.isEmpty()) {
                        return "";
                    }
                    return "\n正文：" + hit.title() + "\n链接：" + hit.url() + "\n" + text + "\n";
                }))
            .collectList()
            .map(parts -> {
                for (String part : parts) {
                    if (part != null && !part.isEmpty()) {
                        builder.append(part);
                    }
                }
                return builder.toString();
            });
    }

    /** 只在当前任务仍是我这条（未被管理员改动）时提交，避免覆盖人工修改。 */
    private Mono<Void> commitWhenUnchanged(Entry done) {
        return store.load().flatMap(current -> {
            var now = current.entries().stream()
                .filter(e -> StudentCountStore.normalize(e.school())
                    .equals(StudentCountStore.normalize(done.school())))
                .findFirst().orElse(null);
            if (now == null || !"RUNNING".equals(now.status())) {
                return Mono.empty();
            }
            var entries = new ArrayList<>(current.entries());
            entries.set(entries.indexOf(now), done);
            long total = StudentCountStore.sumOf(entries);
            // 只有真正算出新值才推进 previousTotal；NEEDS_MANUAL 不改变首屏数字
            long previous = done.count() > 0 ? current.total() : current.previousTotal();
            return store.save(entries, total, previous).then();
        }).then();
    }

    private Mono<Void> fail(Snapshot snapshot, Entry entry, BasicConfig config, String reason) {
        var next = nextRetryAt(config);
        var failed = entry.with("FAILED", 0, "", "", "", false, "",
            entry.attempts() + 1, next, shorten(reason));
        return store.save(replaceEntries(snapshot, failed), snapshot.total(), snapshot.previousTotal())
            .then();
    }

    private static Snapshot replace(Snapshot snapshot, Entry entry) {
        return new Snapshot(replaceEntries(snapshot, entry), snapshot.total(),
            snapshot.previousTotal(), snapshot.computedAt());
    }

    private static List<Entry> replaceEntries(Snapshot snapshot, Entry entry) {
        var entries = new ArrayList<>(snapshot.entries());
        var key = StudentCountStore.normalize(entry.school());
        for (int i = 0; i < entries.size(); i++) {
            if (key.equals(StudentCountStore.normalize(entries.get(i).school()))) {
                entries.set(i, entry);
                return entries;
            }
        }
        entries.add(entry);
        return entries;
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

    /** 管理员手工改数：mode=manual 锁定；mode=ai 则重新允许检索但保留当前值。 */
    public Mono<Map<String, Object>> update(String school, int count, String mode,
                                            String title, String url, String date) {
        var key = StudentCountStore.normalize(school);
        if (key.isEmpty()) {
            return Mono.just(result(school, false, "invalid", "学校名不能为空"));
        }
        if (count < 0 || count > 200_000) {
            return Mono.just(result(school, false, "invalid", "人数需在 0 到 20 万之间"));
        }
        var safeMode = "ai".equals(mode) ? "ai" : "manual";
        return store.load().flatMap(snapshot -> {
            var entries = new ArrayList<>(snapshot.entries());
            var found = entries.stream()
                .filter(e -> key.equals(StudentCountStore.normalize(e.school())))
                .findFirst().orElse(null);
            var status = count > 0 ? (safeMode.equals("manual") ? "DONE" : "DONE") : "NEEDS_MANUAL";
            var entry = new Entry(found == null ? school : found.school(), count, safeMode, status,
                title == null ? "" : title.trim(), url == null ? "" : url.trim(),
                date == null ? "" : date.trim(), false, "", 0, "", Instant.now().toString(), "");
            if (found == null) {
                entries.add(entry);
            } else {
                entries.set(entries.indexOf(found), entry);
            }
            long total = StudentCountStore.sumOf(entries);
            long previous = count > 0 ? snapshot.total() : snapshot.previousTotal();
            return store.save(entries, total, previous)
                .then(Mono.just(result(school, true, "DONE",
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

    /** 后台任务表：含失败原因与下次重试。 */
    public Mono<Map<String, Object>> tasks() {
        return settingConfigMember.getBasicConfig().flatMap(config ->
            store.load().map(snapshot -> {
                var map = new LinkedHashMap<String, Object>();
                map.put("enabled", config.isStudentCountEnabled());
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

    /**
     * 判断重算任务是否到期。空值视为立即到期；脏的 nextRunAt 也按到期处理，
     * 避免一条坏数据让整条 AI 重算队列永久停摆（与 AffinityIncrementalService.dueAt 同口径）。
     */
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
