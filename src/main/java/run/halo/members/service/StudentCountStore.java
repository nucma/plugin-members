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

    public Mono<Snapshot> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> parse(cm.getData() == null ? "" : cm.getData().getOrDefault("snapshot", "")))
            .defaultIfEmpty(new Snapshot(List.of(), 0, 0, ""))
            .onErrorResume(e -> {
                log.warn("[student-count] 读取失败，按空处理: {}", e.toString());
                return Mono.just(new Snapshot(List.of(), 0, 0, ""));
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
            log.warn("[student-count] snapshot 解析失败，按空处理: {}", e.getMessage());
            return new Snapshot(List.of(), 0, 0, "");
        }
    }

    /**
     * 写入整份快照。并发写用 409 重试兜底，避免成员批量通过时互相覆盖。
     */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal) {
        return save(entries, total, previousTotal, Instant.now().toString());
    }

    /** 队列状态变化（入队 / 标记 RUNNING / 失败重试）用指定 computedAt，不冒充成功计算时间。 */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal,
                               String computedAt) {
        var snapshot = new Snapshot(List.copyOf(entries), total, previousTotal,
            computedAt == null ? "" : computedAt);
        String json;
        try {
            json = MAPPER.writeValueAsString(snapshot);
        } catch (Exception e) {
            return Mono.error(e);
        }
        var payload = new LinkedHashMap<String, String>();
        payload.put("snapshot", json);
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(existing -> {
                existing.setData(payload);
                return client.update(existing);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(NAME);
                cm.setMetadata(metadata);
                cm.setData(payload);
                return client.create(cm);
            }))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(250))
                .filter(e -> String.valueOf(e).contains("409")))
            .map(cm -> snapshot);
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
