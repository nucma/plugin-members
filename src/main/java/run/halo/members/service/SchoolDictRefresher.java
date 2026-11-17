package run.halo.members.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.members.service.SchoolDictService.Entry;

/**
 * 字典补全的**唯一**入口：先读落盘字典，只把查不到的校名交给模型，补回来的条目立即落盘。
 *
 * <p>它自己不排期 —— 排期统一由 {@link AffinityRefresher} 管（成员审批通过后十分钟防抖）。
 * 这样「补字典」和「算关联」永远在同一轮里：关联分析拿到的就是刚补全的地理信息，
 * 不会出现「字典新到一所学校，关联却按老字典算」的错位。</p>
 *
 * <p>模型调用失败不会让整轮分析失败：地缘层少几所学校而已，比星图整块空白好。
 * 但模型「答上了却说不是这所学校」的会记进 {@code unknown}，不再反复追问。</p>
 *
 * @since 0.0.36
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SchoolDictRefresher {

    /** unknown 名单上限：超了就不再记新的，避免 ConfigMap 无限膨胀 */
    private static final int MAX_UNKNOWN = 100;

    private final SchoolDictStore store;
    private final ObjectProvider<SchoolDictService> dictService;

    /** 只读，不调模型：给接口拼 {@code schools[]} 用。 */
    public Mono<Map<String, Entry>> peek(List<String> schools) {
        return store.load().map(dict -> resolve(dict.entries(), schools));
    }

    /** 补齐缺失条目后，返回「成员填的校名 → 字典条目」。 */
    public Mono<Map<String, Entry>> ensure(List<String> schools) {
        return store.load().flatMap(dict -> {
            var entries = new ArrayList<>(dict.entries());
            var unknown = new ArrayList<>(dict.unknown());
            var missing = new ArrayList<String>();
            for (var school : schools) {
                if (SchoolDictStore.find(entries, school) == null && notUnknown(unknown, school)) {
                    missing.add(school);
                }
            }
            var service = dictService.getIfAvailable();
            if (missing.isEmpty() || service == null) {
                return Mono.just(resolve(entries, schools));
            }
            return service.complete(missing)
                .flatMap(got -> {
                    merge(entries, got);
                    // 这一轮模型答上了却没给出这所学校 = 它认不出，记下来别再问
                    for (var school : missing) {
                        if (SchoolDictStore.find(entries, school) == null
                            && unknown.size() < MAX_UNKNOWN && notUnknown(unknown, school)) {
                            unknown.add(school);
                        }
                    }
                    return store.saveAll(entries, unknown);
                })
                .thenReturn(resolve(entries, schools))
                .onErrorResume(error -> {
                    log.warn("[school-dict] 本轮补全失败，按现有字典继续: {}", error.toString());
                    return Mono.just(resolve(entries, schools));
                });
        });
    }

    private static boolean notUnknown(List<String> unknown, String school) {
        var key = SchoolDictStore.normalize(school);
        return unknown.stream().noneMatch(one -> SchoolDictStore.normalize(one).equals(key));
    }

    private static void merge(List<Entry> entries, List<Entry> incoming) {
        for (Entry entry : incoming) {
            var existing = SchoolDictStore.find(entries, entry.name());
            if (existing == null) {
                entries.add(entry);
                continue;
            }
            // 人工核对过的条目不被模型覆盖；模型只填空字段
            entries.set(entries.indexOf(existing),
                existing.verified() ? existing : override(existing, entry));
        }
    }

    private static Entry override(Entry existing, Entry incoming) {
        return new Entry(existing.name(),
            pick(existing.alias(), incoming.alias()),
            blank(existing.province()) ? incoming.province() : existing.province(),
            blank(existing.city()) ? incoming.city() : existing.city(),
            blank(existing.district()) ? incoming.district() : existing.district(),
            blank(existing.stage()) ? incoming.stage() : existing.stage(),
            blank(existing.type()) ? incoming.type() : existing.type(),
            blank(existing.authority()) ? incoming.authority() : existing.authority(),
            existing.circles() == null || existing.circles().isEmpty()
                ? incoming.circles() : existing.circles(),
            blank(existing.src()) ? incoming.src() : existing.src(),
            blank(existing.srcUrl()) ? incoming.srcUrl() : existing.srcUrl(),
            existing.group() == null ? incoming.group() : existing.group(),
            existing.operator() == null ? incoming.operator() : existing.operator(),
            existing.source(), existing.verified());
    }

    private static List<String> pick(List<String> kept, List<String> incoming) {
        if (kept != null && !kept.isEmpty()) {
            return kept;
        }
        return incoming == null ? List.of() : incoming;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static Map<String, Entry> resolve(List<Entry> entries, List<String> schools) {
        var map = new LinkedHashMap<String, Entry>();
        for (var school : schools) {
            var entry = SchoolDictStore.find(entries, school);
            if (entry != null) {
                map.put(school, entry);
            }
        }
        return map;
    }
}
