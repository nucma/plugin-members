package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 关系网的**增量覆盖层**（ConfigMap 持久化，重启不丢）。
 *
 * <p>基线仍由 {@link AffinityCacheStore} 保存「全量分析结果」。新成员或学校变更时不去动基线，
 * 只在这里为那所学校留一份「它 vs 其他所有学校」的边；前台读的时候把两层合并。
 * 失败的任务也留在这里，等到每天指定时段重试，成功前旧关系一直可用。</p>
 *
 * <p>键名：{@code plugin-members-affinity-overlay}，data.entries 是一段 JSON。</p>
 *
 * @since 0.0.50
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AffinityOverlayStore {

    public static final String NAME = "plugin-members-affinity-overlay";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;

    /**
     * @param status    PENDING / RUNNING / DONE / FAILED
     * @param nextRunAt ISO-8601；PENDING/FAILED 用它判断何时该跑
     * @param links     已完成时保存的边（只含这所学校与其他学校的边）
     */
    public record Entry(String school, String status, int attempts, String nextRunAt,
                        String updatedAt, String error, JsonNode links) {

        public static Entry pending(String school, String nextRunAt, String updatedAt,
                                    JsonNode previousLinks) {
            return new Entry(school, "PENDING", 0, nextRunAt, updatedAt, "", previousLinks);
        }

        public int linkCount() {
            return links != null && links.isArray() ? links.size() : 0;
        }
    }

    public record Overlay(Map<String, Entry> entries) {

        public static Overlay empty() {
            return new Overlay(new LinkedHashMap<>());
        }

        public Entry get(String school) {
            return entries.get(school);
        }

        public Overlay with(Entry entry) {
            var next = new LinkedHashMap<>(entries);
            next.put(entry.school(), entry);
            return new Overlay(next);
        }

        public Overlay without(String school) {
            var next = new LinkedHashMap<>(entries);
            next.remove(school);
            return new Overlay(next);
        }
    }

    public Mono<Overlay> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> parse(cm.getData() == null ? null : cm.getData().get("entries")))
            .defaultIfEmpty(Overlay.empty());
    }

    private Overlay parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Overlay.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(raw);
            var entries = new LinkedHashMap<String, Entry>();
            JsonNode node = root.path("entries");
            if (node.isObject()) {
                node.fields().forEachRemaining(field -> {
                    JsonNode one = field.getValue();
                    if (!one.isObject()) {
                        return;
                    }
                    JsonNode links = one.get("links");
                    entries.put(field.getKey(), new Entry(
                        one.path("school").asText(field.getKey()),
                        one.path("status").asText("PENDING"),
                        one.path("attempts").asInt(0),
                        one.path("nextRunAt").asText(""),
                        one.path("updatedAt").asText(""),
                        one.path("error").asText(""),
                        links != null && !links.isNull() ? links : null));
                });
            }
            return new Overlay(entries);
        } catch (Exception e) {
            // 坏数据不能让关系网接口整体 500：按空覆盖层处理，下一次写入会覆盖它
            log.warn("[affinity] 增量覆盖层解析失败，按空处理: {}", e.getMessage());
            return Overlay.empty();
        }
    }

    /** fetch → update/create；乐观锁冲突时重取一次再写，避免事件与定时任务互踩。 */
    public Mono<Overlay> save(Overlay overlay) {
        String json;
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("version", 1);
            ObjectNode entries = root.putObject("entries");
            for (var entry : overlay.entries().values()) {
                ObjectNode one = entries.putObject(entry.school());
                one.put("school", entry.school());
                one.put("status", entry.status());
                one.put("attempts", entry.attempts());
                one.put("nextRunAt", entry.nextRunAt() == null ? "" : entry.nextRunAt());
                one.put("updatedAt", entry.updatedAt() == null ? "" : entry.updatedAt());
                one.put("error", entry.error() == null ? "" : entry.error());
                if (entry.links() != null) {
                    one.set("links", entry.links());
                } else {
                    one.putArray("links");
                }
            }
            json = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            return Mono.error(e);
        }

        var payload = new LinkedHashMap<String, String>();
        payload.put("entries", json);
        return write(payload)
            .retryWhen(Retry.backoff(3, Duration.ofMillis(250))
                .filter(error -> error != null && String.valueOf(error.getMessage()).contains("409")))
            .map(cm -> overlay);
    }

    private Mono<ConfigMap> write(Map<String, String> payload) {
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
            }));
    }

    public Mono<Void> clear() {
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(client::delete)
            .then();
    }
}
