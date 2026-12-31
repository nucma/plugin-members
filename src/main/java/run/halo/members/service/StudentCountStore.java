package run.halo.members.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import java.time.Duration;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 覆盖在校生统计的持久化层。
 *
 * <p>按<b>学校</b>存，不是按成员：同一所学校有多个成员账号时只算一次。ConfigMap
 * {@code plugin-members-school-students} 的 data.snapshot 是一份 JSON 快照，
 * 含逐校条目、当前总数、上次总数和计算时间。总数只在重算时更新，
 * 前台每次加载重播「上次 → 本次」的动画，不会因为刷新把数字越滚越大。</p>
 *
 * @since 0.0.52
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StudentCountStore {

    public static final String NAME = "plugin-members-school-students";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;

    /**
     * @param count         在校生数；0 或负数表示还没拿到
     * @param mode          ai=允许按月重算；manual=人工锁定，AI 永不覆盖
     * @param status        PENDING / RUNNING / DONE / ESTIMATED / FAILED / NEEDS_MANUAL
     * @param estimated     是否是基于依据的估算（不是原文直接给出的数字）
     * @param basis         估算依据说明；直接取数时为空
     */
    public record Entry(String school, int count, String mode, String status,
                        String sourceTitle, String sourceUrl, String sourceDate,
                        boolean estimated, String basis, int attempts,
                        String nextRunAt, String updatedAt, String error) {

        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("school", nullToEmpty(school));
            map.put("count", count);
            map.put("mode", nullToEmpty(mode));
            map.put("status", nullToEmpty(status));
            map.put("sourceTitle", nullToEmpty(sourceTitle));
            map.put("sourceUrl", nullToEmpty(sourceUrl));
            map.put("sourceDate", nullToEmpty(sourceDate));
            map.put("estimated", estimated);
            map.put("basis", nullToEmpty(basis));
            map.put("attempts", attempts);
            map.put("nextRunAt", nullToEmpty(nextRunAt));
            map.put("updatedAt", nullToEmpty(updatedAt));
            map.put("error", nullToEmpty(error));
            return map;
        }

        public Entry with(String status, int count, String sourceTitle, String sourceUrl,
                          String sourceDate, boolean estimated, String basis,
                          int attempts, Instant nextRunAt, String error) {
            return new Entry(school, count, mode, status, sourceTitle, sourceUrl, sourceDate,
                estimated, basis, attempts,
                nextRunAt == null ? "" : nextRunAt.toString(), Instant.now().toString(), error);
        }
    }

    public record Snapshot(List<Entry> entries, long total, long previousTotal,
                           String computedAt) {
    }

    /**
     * 读取快照。ConfigMap 不存在视为首次安装返回空快照；
     * 读取失败或内容损坏时抛错（fail-closed），绝不当成空快照返回，避免后续整份覆盖丢数据。
     */
    public Mono<Snapshot> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> parse(cm.getData() == null ? "" : cm.getData().getOrDefault("snapshot", "")))
            .defaultIfEmpty(new Snapshot(List.of(), 0, 0, ""))
            .onErrorMap(e -> !(e instanceof IllegalStateException), e -> {
                log.warn("[student-count] 读取快照失败，已拒绝按空快照处理: {}", e.toString());
                return new IllegalStateException("读取在校生统计快照失败，已暂停更新以保护已有数据", e);
            });
    }

    private Snapshot parse(String json) {
        if (json == null || json.isBlank()) {
            return new Snapshot(List.of(), 0, 0, "");
        }
        try {
            var node = MAPPER.readTree(json);
            var entries = new ArrayList<Entry>();
            if (node.hasNonNull("entries") && node.get("entries").isArray()) {
                for (var item : node.get("entries")) {
                    entries.add(MAPPER.treeToValue(item, Entry.class));
                }
            }
            return new Snapshot(entries,
                node.path("total").asLong(0),
                node.path("previousTotal").asLong(0),
                node.path("computedAt").asText(""));
        } catch (Exception e) {
            log.warn("[student-count] snapshot 解析失败，按拒绝覆盖处理: {}", e.getMessage());
            throw new IllegalStateException("在校生统计快照损坏，已暂停更新以保护已有数据", e);
        }
    }

    /**
     * 写入快照：按学校合并（本次传入的学校覆盖旧条目，未传入的学校保留），
     * 写冲突（409）时重新读取最新快照再合并重试，避免并发修改互相覆盖。
     */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal) {
        return save(entries, total, previousTotal, Instant.now().toString());
    }

    /** 队列状态变化（入队 / 标记 RUNNING / 失败重试）用指定 computedAt，不冒充成功计算时间。 */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal,
                               String computedAt) {
        return saveAttempt(entries, previousTotal, computedAt, 0);
    }

    private Mono<Snapshot> saveAttempt(List<Entry> entries, long previousTotal,
                                       String computedAt, int attempt) {
        final String stamp = computedAt == null ? "" : computedAt;
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(existing -> {
                var existingJson = existing.getData() == null ? ""
                    : existing.getData().getOrDefault("snapshot", "");
                var mergedEntries = mergeEntries(existingJson, entries);
                var merged = new Snapshot(List.copyOf(mergedEntries), sumOf(mergedEntries),
                    previousTotal, stamp);
                existing.setData(payloadOf(merged));
                return client.update(existing).thenReturn(merged);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var merged = new Snapshot(List.copyOf(entries), sumOf(entries), previousTotal, stamp);
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(NAME);
                cm.setMetadata(metadata);
                cm.setData(payloadOf(merged));
                return client.create(cm).thenReturn(merged);
            }))
            .onErrorResume(error -> isConflict(error) && attempt < 3
                ? Mono.delay(Duration.ofMillis(150L * (attempt + 1)))
                    .then(saveAttempt(entries, previousTotal, computedAt, attempt + 1))
                : Mono.error(error));
    }

    /** 合并：先放最新快照里的全部学校，再用本次传入的学校逐条覆盖（同校以本次为准）。 */
    private List<Entry> mergeEntries(String existingJson, List<Entry> incoming) {
        var merged = new LinkedHashMap<String, Entry>();
        if (existingJson != null && !existingJson.isBlank()) {
            var latest = parse(existingJson);
            for (var entry : latest.entries()) {
                merged.put(normalize(entry.school()), entry);
            }
        }
        if (incoming != null) {
            for (var entry : incoming) {
                merged.put(normalize(entry.school()), entry);
            }
        }
        return new ArrayList<>(merged.values());
    }

    private Map<String, String> payloadOf(Snapshot snapshot) {
        try {
            var payload = new LinkedHashMap<String, String>();
            payload.put("snapshot", MAPPER.writeValueAsString(snapshot));
            return payload;
        } catch (Exception e) {
            throw new IllegalStateException("序列化在校生统计快照失败", e);
        }
    }

    private static boolean isConflict(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            var text = String.valueOf(cursor.getMessage());
            if (text.contains("409") || text.contains("OptimisticLock")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /** 当前总数按「有有效数字的学校」重新累加，同一学校只记一次。 */
    public static long sumOf(List<Entry> entries) {
        long total = 0;
        var seen = new java.util.HashSet<String>();
        for (var entry : entries) {
            if (entry.count() > 0 && seen.add(normalize(entry.school()))) {
                total += entry.count();
            }
        }
        return total;
    }

    public static String normalize(String school) {
        return school == null ? "" : school.replaceAll("[\\s·•・]", "").trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
