package run.halo.members.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.members.Member;
import run.halo.members.ReviewMemberEvent;
import run.halo.members.MemberSchoolChangedEvent;

/**
 * 学校关联分析的**唯一**触发点。
 *
 * <p>口径（2026-11-17 定）：<b>每增加一个成员分析一次，不做实时分析。</b></p>
 * <ul>
 *   <li>成员审批通过（{@link ReviewMemberEvent}）→ 防抖 <b>10 分钟</b>后跑一次：
 *       批量导入 / 连批通过多位成员只算一轮，不会一人一次；</li>
 *   <li>跑之前先补学校字典（{@link SchoolDictRefresher}），再拿字典里的省市区县去算关联，
 *       两步共用同一轮防抖；</li>
 *   <li>前台打开关系网只读 {@link AffinityCacheStore} 里的快照；
 *       发现学校集合变了才在后台补算，本次请求仍返回旧快照（不阻塞访客）；</li>
 *   <li>同一签名（学校集合 + 维度 + 条数）算过就不再算 —— 点开页面一百次也只算一次。</li>
 * </ul>
 *
 * <p>分析用的是 AI Foundation 的默认模型，模型调用带 30 秒超时；失败不写缓存，
 * 下一轮成员变化或手动刷新会重试。</p>
 *
 * @since 0.0.35
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AffinityRefresher {

    /**
     * 关闭增量时，审批通过后等这么久再算：连批多个成员、批量导入合并成一轮。
     * 10 分钟是 2026-11-17 定的口径 —— 后台模型免费但没有配额提示，宁可让新成员等一等，
     * 也不要在一次导入里打出几十次模型调用。
     */
    private static final Duration DEBOUNCE = Duration.ofMinutes(10);
    /** 前台发现集合变了之后，延迟这么久在后台补算 */
    private static final Duration LAZY_DELAY = Duration.ofSeconds(3);
    /** 分析失败后的冷却期：期间不再自动重算，避免访客刷页面把模型打成节流 */
    private static final Duration RETRY_BACKOFF = Duration.ofMinutes(10);

    private final ObjectProvider<SchoolAffinityService> affinityService;
    private final SettingConfigMember settingConfigMember;
    private final AffinityCacheStore store;
    private final SchoolDictRefresher schoolDict;
    private final AffinitySchoolResolver schoolResolver;
    private final AffinityIncrementalService incremental;

    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final AtomicReference<Mono<AffinityCacheStore.Snapshot>> inFlight =
        new AtomicReference<>();
    /** 上一次分析失败的时间戳（0 表示没失败过），用于失败冷却 */
    private final java.util.concurrent.atomic.AtomicLong lastFailureAt =
        new java.util.concurrent.atomic.AtomicLong();

    /** 成员审批通过：可见集合变了，安排这所学校与其他学校的增量分析 */
    @EventListener(ReviewMemberEvent.class)
    public void onReview(ReviewMemberEvent event) {
        enqueue(event.getMember());
    }

    /** 已通过成员改了学校：只重算新学校，旧关系留在基线里 */
    @EventListener(MemberSchoolChangedEvent.class)
    public void onSchoolChanged(MemberSchoolChangedEvent event) {
        enqueue(event.getMember());
    }

    private void enqueue(Member member) {
        settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isAffinityIncrementalEnabled()) {
                    // 管理员显式关掉增量时退回原来的 10 分钟全量口径
                    schedule(DEBOUNCE);
                    return reactor.core.publisher.Mono.empty();
                }
                return incremental.enqueueFromMember(member,
                    Duration.ofMinutes(config.effectiveIncrementalDelayMinutes()));
            })
            .subscribe(unused -> { },
                error -> log.warn("[affinity] 增量任务入队失败: {}", error.toString()));
    }

    /** 最近一次分析是否失败，且仍在冷却期内 */
    public boolean coolingDown() {
        var at = lastFailureAt.get();
        return at > 0 && System.currentTimeMillis() - at < RETRY_BACKOFF.toMillis();
    }

    public void schedule(Duration delay) {
        schedule(delay, false);
    }

    /** 防抖排期：已有一轮在排队就不再叠加，避免批量审批时打出一串模型调用 */
    public void schedule(Duration delay, boolean force) {
        if (!force && coolingDown()) {
            log.debug("[affinity] 上次分析失败，冷却中，跳过本轮");
            return;
        }
        if (!scheduled.compareAndSet(false, true)) {
            return;
        }
        var millis = Math.max(0, delay.toMillis());
        Schedulers.parallel().schedule(() -> {
            scheduled.set(false);
            refresh(false, null, -1)
                .subscribe(snapshot -> log.debug("[affinity] 后台分析完成，学校 {} 所",
                        snapshot.schools().size()),
                    error -> log.warn("[affinity] 后台分析失败: {}", error.toString()));
        }, millis, TimeUnit.MILLISECONDS);
    }

    /**
     * 给接口用的读路径：只读缓存，不在请求里调模型。
     * 若学校集合与缓存指纹不一致（新增 / 删除成员、改了学校），排一轮后台补算。
     */
    public Mono<AffinityCacheStore.Snapshot> snapshotOrSchedule(List<String> aspects,
                                                                int maxLinks) {
        return settingConfigMember.getBasicConfig().flatMap(config ->
            schoolResolver.currentSchools().flatMap(schools -> {
                var signature = AffinityCacheStore.signatureOf(schools, aspects, maxLinks);
                return store.load().map(snapshot -> {
                    var stale = snapshot.links() == null || !signature.equals(snapshot.signature());
                    // 增量模式下学校变化由事件负责入队；访客刷页面不再触发全量重算。
                    if (stale && !config.isAffinityIncrementalEnabled()) {
                        schedule(LAZY_DELAY);
                    }
                    // schools 用「当前」的集合：前台要如实显示参与分析了几所学校
                    return new AffinityCacheStore.Snapshot(schools, snapshot.signature(),
                        snapshot.generatedAt(), snapshot.links());
                });
            }));
    }

    /**
     * 真正跑分析。{@code force = false} 时签名没变就直接返回旧快照（不调模型）；
     * 单飞：并发的刷新请求共用同一个在途 Mono，不会同时压两次模型。
     */
    public Mono<AffinityCacheStore.Snapshot> refresh(boolean force, List<String> aspectsIn,
                                                     int maxLinksIn) {
        Mono<AffinityCacheStore.Snapshot> computation =
            settingConfigMember.getBasicConfig().flatMap(config -> {
                var aspects = aspectsIn != null ? aspectsIn : config.effectiveAffinityAspects();
                var maxLinks = maxLinksIn > 0 ? maxLinksIn : config.effectiveAffinityMaxLinks();
                return schoolResolver.currentSchools().flatMap(schools -> {
                    var signature = AffinityCacheStore.signatureOf(schools, aspects, maxLinks);
                    return store.load().flatMap(existing -> {
                        var fresh = existing.links() != null
                            && signature.equals(existing.signature());
                        if (!force && fresh) {
                            return Mono.just(snapshotOf(schools, existing));
                        }
                        var service = affinityService.getIfAvailable();
                        if (service == null) {
                            return Mono.just(snapshotOf(schools, existing));
                        }
                        if (schools.size() < 2) {
                            return store.save(schools, signature, List.of())
                                .flatMap(saved -> incremental.clear().thenReturn(saved));
                        }
                        // 先补字典再算关联：模型拿到的省 / 市 / 区县来自落盘字典，
                        // 不用它自己猜，也不会出现「字典新到一所学校、关联还按老字典算」。
                        return schoolDict.ensure(schools)
                            .flatMap(dict -> service.analyze(schools,
                                new SchoolAffinityService.AffinityOptions(
                                    Set.copyOf(aspects), maxLinks, geoOf(dict))))
                            .flatMap(links -> {
                                lastFailureAt.set(0);
                                // 全量结果已经覆盖增量层，清掉旧任务避免它反过来盖新基线
                                return store.save(schools, signature, links)
                                    .flatMap(saved -> incremental.clear().thenReturn(saved));
                            })
                            .onErrorResume(error -> {
                                lastFailureAt.set(System.currentTimeMillis());
                                log.warn("[affinity] 分析失败，保留上一份缓存: {}",
                                    error.toString());
                                return Mono.just(snapshotOf(schools, existing));
                            });
                    });
                });
            }).cache();

        var existing = inFlight.get();
        if (existing == null) {
            if (inFlight.compareAndSet(null, computation)) {
                return computation
                    .doFinally(signal -> inFlight.compareAndSet(computation, null));
            }
            existing = inFlight.get();
        }
        return existing == null ? computation : existing;
    }

    /** 提示词里的一行地理摘要：校名 → 「省 … / 市 … / 区县 …」。 */
    private static Map<String, String[]> geoOf(
        Map<String, run.halo.members.service.SchoolDictService.Entry> dict) {
        var geo = new LinkedHashMap<String, String[]>();
        dict.forEach((school, entry) -> geo.put(school, entry.geoLine()));
        return geo;
    }

    private AffinityCacheStore.Snapshot snapshotOf(List<String> schools,
                                                   AffinityCacheStore.Snapshot snapshot) {
        return new AffinityCacheStore.Snapshot(schools, snapshot.signature(),
            snapshot.generatedAt(), snapshot.links());
    }
}
