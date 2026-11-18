package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.members.Member;

/**
 * 关系网三层缓存的增量层。
 *
 * <p>基线（{@link AffinityCacheStore}）保留原全量结果不动；新成员或学校变更只在这里算
 * 「这所学校 vs 其他所有学校」并覆盖同名学校的旧边；失败的任务留到每天指定时段重试，
 * 期间前台继续用旧边。管理员全量重算会清空本层。</p>
 *
 * @since 0.0.50
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AffinityIncrementalService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ERROR_LENGTH = 300;

    private final ObjectProvider<SchoolAffinityService> affinityService;
    private final SettingConfigMember settingConfigMember;
    private final AffinityOverlayStore overlay;
    private final SchoolDictRefresher schoolDict;
    private final AffinitySchoolResolver schoolResolver;

    /** 同一时刻只跑一个增量任务：模型调用慢，排队比并发稳。 */
    private final AtomicBoolean running = new AtomicBoolean();

    /** 新成员 / 学校变更入队；延迟由后台设置控制，默认 3 分钟。 */
    public Mono<Void> enqueueFromMember(Member member, Duration delay) {
        String school = schoolResolver.schoolOf(member);
        return enqueue(school, delay);
    }

    public Mono<Void> enqueue(String school, Duration delay) {
        if (school == null || school.isBlank()) {
            return Mono.empty();
        }
        String name = school.trim();
        var now = Instant.now();
        String nextRunAt = now.plus(delay == null ? Duration.ZERO : delay).toString();
        return overlay.load()
            .flatMap(current -> {
                var previous = current.get(name);
                var entry = AffinityOverlayStore.Entry.pending(name, nextRunAt, now.toString(),
                    previous == null ? null : previous.links());
                return overlay.save(current.with(entry));
            })
            .then();
    }

    /** 每分钟扫一次待算 / 失败到点的学校；每次只跑一所，跑完下一分钟继续。 */
    @Scheduled(fixedDelay = 60000)
    public void retryDue() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        runDue()
            .doFinally(signal -> running.set(false))
            .subscribe(result -> log.debug("[affinity] 增量任务完成: {}", result),
                error -> log.warn("[affinity] 增量任务调度失败: {}", error.toString()));
    }

    private Mono<AffinityOverlayStore.Overlay> runDue() {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isAffinityIncrementalEnabled()) {
                    return Mono.empty();
                }
                var now = Instant.now();
                return overlay.load()
                    .flatMap(current -> {
                        var due = current.entries().values().stream()
                            .filter(entry -> "PENDING".equals(entry.status())
                                || "FAILED".equals(entry.status()))
                            .filter(entry -> !dueAt(entry).isAfter(now))
                            .sorted(Comparator.comparing(this::dueAt))
                            .findFirst();
                        return due.map(entry -> runOne(entry.school())).orElse(Mono.empty());
                    });
            });
    }

    /** 管理员手动重算某个成员 / 某所学校；不等后台设置的延迟。 */
    public Mono<Map<String, Object>> refreshNow(String memberName, String schoolIn) {
        Mono<String> resolve = schoolIn != null && !schoolIn.isBlank()
            ? Mono.just(schoolIn.trim())
            : schoolResolver.schoolOfMember(memberName);
        return resolve.flatMap(school -> schoolResolver.currentSchools()
            .flatMap(schools -> {
                if (school.isEmpty() || !schools.contains(school)) {
                    return Mono.just(result(school, false, "not-found", "找不到该成员对应的学校"));
                }
                if (!running.compareAndSet(false, true)) {
                    return Mono.just(result(school, false, "RUNNING", "已有增量任务在跑，请稍后再试"));
                }
                return enqueue(school, Duration.ZERO)
                    .then(runOne(school))
                    .map(overlayAfter -> {
                        var entry = overlayAfter.get(school);
                        String status = entry == null ? "DONE" : entry.status();
                        String message = "DONE".equals(status)
                            ? "已重算 " + entry.linkCount() + " 条关系"
                            : "任务已提交，状态 " + status;
                        return result(school, true, status, message);
                    })
                    .doFinally(signal -> running.set(false))
                    .onErrorResume(error -> {
                        running.set(false);
                        return Mono.just(result(school, false, "FAILED", error.toString()));
                    });
            }));
    }

    private Map<String, Object> result(String school, boolean accepted, String status,
                                       String message) {
        var map = new LinkedHashMap<String, Object>();
        map.put("school", school);
        map.put("accepted", accepted);
        map.put("status", status);
        map.put("message", message);
        return map;
    }

    /** 真正跑一所学校：先落 RUNNING，再算，成功 DONE，失败 FAILED + 明日重试时间。 */
    private Mono<AffinityOverlayStore.Overlay> runOne(String school) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> overlay.load()
                .flatMap(current -> {
                    var previous = current.get(school);
                    if (previous == null) {
                        return Mono.empty();
                    }
                    var started = new AffinityOverlayStore.Entry(school, "RUNNING",
                        previous.attempts() + 1, "", Instant.now().toString(), "",
                        previous.links());
                    return overlay.save(current.with(started))
                        .flatMap(saved -> compute(school, started, config));
                }));
    }

    private Mono<AffinityOverlayStore.Overlay> compute(String school,
                                                       AffinityOverlayStore.Entry started,
                                                       SettingConfigMember.BasicConfig config) {
        var service = affinityService.getIfAvailable();
        if (service == null) {
            return fail(school, started, config, "AI Foundation 不可用");
        }
        return schoolResolver.currentSchools()
            .flatMap(schools -> {
                if (!schools.contains(school)) {
                    // 成员已不在这所学校：清掉这条待算，基线里旧边等全量刷新时自然消失
                    return overlay.load().flatMap(current -> overlay.save(current.without(school)));
                }
                var aspects = config.effectiveAffinityAspects();
                var signature = AffinityCacheStore.signatureOf(schools, aspects,
                    config.effectiveAffinityMaxLinks());
                var maxLinks = Math.min(AffinitySchoolResolver.MAX_SCHOOLS,
                    Math.max(config.effectiveAffinityMaxLinks(), schools.size()));
                return schoolDict.ensure(schools)
                    .flatMap(dict -> service.analyze(schools,
                        new SchoolAffinityService.AffinityOptions(Set.copyOf(aspects), maxLinks,
                            geoOf(dict))))
                    .flatMap(links -> {
                        List<SchoolAffinityService.AffinityLink> mine = links.stream()
                            .filter(link -> involves(link, school))
                            .toList();
                        var done = new AffinityOverlayStore.Entry(school, "DONE",
                            started.attempts(), "", Instant.now().toString(), "",
                            MAPPER.valueToTree(mine));
                        return overlay.load()
                            .flatMap(current -> overlay.save(current.with(done)));
                    })
                    .onErrorResume(error -> fail(school, started, config, error.toString()));
            });
    }

    private Mono<AffinityOverlayStore.Overlay> fail(String school,
                                                    AffinityOverlayStore.Entry started,
                                                    SettingConfigMember.BasicConfig config,
                                                    String reason) {
        var failed = new AffinityOverlayStore.Entry(school, "FAILED", started.attempts(),
            nextRetryAt(config).toString(), Instant.now().toString(), shorten(reason),
            started.links());
        return overlay.load().flatMap(current -> overlay.save(current.with(failed)));
    }

    private static boolean involves(SchoolAffinityService.AffinityLink link, String school) {
        return school.equals(link.a()) || school.equals(link.b());
    }

    private static Map<String, String[]> geoOf(
        Map<String, run.halo.members.service.SchoolDictService.Entry> dict) {
        var geo = new LinkedHashMap<String, String[]>();
        dict.forEach((school, entry) -> geo.put(school, entry.geoLine()));
        return geo;
    }

    private Instant dueAt(AffinityOverlayStore.Entry entry) {
        if (entry.nextRunAt() == null || entry.nextRunAt().isBlank()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(entry.nextRunAt());
        } catch (DateTimeParseException e) {
            return Instant.EPOCH;
        }
    }

    private Instant nextRetryAt(SettingConfigMember.BasicConfig config) {
        var now = OffsetDateTime.now(ZoneId.systemDefault());
        var time = LocalDate.now(ZoneId.systemDefault())
            .atTime(config.effectiveRetryHour(), config.effectiveRetryMinute())
            .atZone(ZoneId.systemDefault()).toOffsetDateTime();
        if (!time.isAfter(now)) {
            time = time.plusDays(1);
        }
        return time.toInstant();
    }

    private static String shorten(String message) {
        if (message == null) {
            return "";
        }
        return message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) : message;
    }

    /** 基线 + 增量覆盖：基线先入，增量按学校顺序覆盖同一对学校，旧边保持原样。 */
    public Mono<AffinityCacheStore.Snapshot> merge(AffinityCacheStore.Snapshot snapshot) {
        if (snapshot == null || snapshot.links() == null) {
            return Mono.just(snapshot);
        }
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isAffinityIncrementalEnabled()) {
                    return Mono.just(snapshot);
                }
                return overlay.load().map(current -> {
                    var byPair = new LinkedHashMap<String, JsonNode>();
                    for (JsonNode link : snapshot.links()) {
                        byPair.put(pairKey(link), link);
                    }
                    var entries = new ArrayList<>(current.entries().values());
                    entries.sort(Comparator.comparing(AffinityOverlayStore.Entry::school));
                    for (var entry : entries) {
                        if (!"DONE".equals(entry.status()) || entry.links() == null) {
                            continue;
                        }
                        for (JsonNode link : entry.links()) {
                            byPair.put(pairKey(link), link);
                        }
                    }
                    return new AffinityCacheStore.Snapshot(snapshot.schools(), snapshot.signature(),
                        snapshot.generatedAt(), MAPPER.valueToTree(byPair.values()));
                });
            });
    }

    private static String pairKey(JsonNode link) {
        String a = link.path("a").asText("");
        String b = link.path("b").asText("");
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    /** 后台任务列表：含待算 / 跑中 / 失败，方便管理员看到哪所学校还没算出来。 */
    public Mono<Map<String, Object>> tasks() {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> overlay.load().map(current -> {
                var map = new LinkedHashMap<String, Object>();
                map.put("enabled", config.isAffinityIncrementalEnabled());
                map.put("retryAt", String.format("%02d:%02d", config.effectiveRetryHour(),
                    config.effectiveRetryMinute()));
                int pending = 0;
                int running = 0;
                int done = 0;
                int failed = 0;
                var items = new ArrayList<Map<String, Object>>();
                var entries = new ArrayList<>(current.entries().values());
                entries.sort(Comparator.comparing(AffinityOverlayStore.Entry::school));
                for (var entry : entries) {
                    switch (entry.status()) {
                        case "PENDING" -> pending++;
                        case "RUNNING" -> running++;
                        case "DONE" -> done++;
                        case "FAILED" -> failed++;
                        default -> {
                        }
                    }
                    var one = new LinkedHashMap<String, Object>();
                    one.put("school", entry.school());
                    one.put("status", entry.status());
                    one.put("attempts", entry.attempts());
                    one.put("nextRunAt", entry.nextRunAt());
                    one.put("updatedAt", entry.updatedAt());
                    one.put("error", entry.error());
                    one.put("linkCount", entry.linkCount());
                    items.add(one);
                }
                var counts = new LinkedHashMap<String, Object>();
                counts.put("pending", pending);
                counts.put("running", running);
                counts.put("done", done);
                counts.put("failed", failed);
                map.put("counts", counts);
                map.put("items", items);
                return map;
            }));
    }

    /** 全量重算成功后调用：增量层已经并进基线，留着反而会盖掉新基线。 */
    public Mono<Void> clear() {
        return overlay.clear();
    }

    /** 给读接口用的摘要，不放 school/error 等明细，匿名可见不会泄露后台状态。 */
    public Mono<Map<String, Object>> summary() {
        return tasks().map(tasks -> {
            var map = new LinkedHashMap<String, Object>();
            map.put("enabled", tasks.get("enabled"));
            map.put("counts", tasks.get("counts"));
            return map;
        });
    }
}
