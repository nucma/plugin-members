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
    /** 墓碑有效期：30 天后自动过期，避免同名学校合法重新加入被永久过滤（HALO-077/154/218）。 */
    public static final Duration TOMBSTONE_TTL = Duration.ofDays(30);
    private static final String TOMBSTONE_SEP = "|";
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
                           String computedAt, List<String> tombstones) {

        public Snapshot(List<Entry> entries, long total, long previousTotal, String computedAt) {
            this(entries, total, previousTotal, computedAt, List.of());
        }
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
            var tombstones = new ArrayList<String>();
            if (node.hasNonNull("tombstones") && node.get("tombstones").isArray()) {
                for (var item : node.get("tombstones")) {
                    if (item.isTextual() && !item.asText().isBlank()) {
                        tombstones.add(stampTombstone(item.asText(), Instant.now()));
                    }
                }
            }
            return new Snapshot(entries,
                node.path("total").asLong(0),
                node.path("previousTotal").asLong(0),
                node.path("computedAt").asText(""),
                List.copyOf(tombstones));
        } catch (Exception e) {
            log.warn("[student-count] snapshot 解析失败，按拒绝覆盖处理: {}", e.getMessage());
            throw new IllegalStateException("在校生统计快照损坏，已暂停更新以保护已有数据", e);
        }
    }

    /**
     * 写入快照：以本次传入的完整学校集合为准（replace 语义，HALO-077/154）。
     * 旧实现把本次条目合并进旧快照，导致对账删除的学校被复活、公开总数虚高；
     * 所有调用方都先 load 全量再改后 save，因此整份替换即正确结果。
     * 写冲突（409）时重新读取最新快照后按本次结果重试。
     */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal) {
        return save(entries, total, previousTotal, Instant.now().toString());
    }

    /** 队列状态变化（入队 / 标记 RUNNING / 失败重试）用指定 computedAt，不冒充成功计算时间。 */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal,
                               String computedAt) {
        return save(entries, total, previousTotal, computedAt, java.util.Set.of());
    }

    /**
     * 带删除墓碑的保存：冲突重试时，远端快照中属于 {@code deletedSchools} 的学校绝不合并回来，
     * 避免乐观锁冲突让对账删除的旧校复活（HALO-077/154/218）。
     */
    public Mono<Snapshot> save(List<Entry> entries, long total, long previousTotal,
                               String computedAt, java.util.Set<String> deletedSchools) {
        return saveAttempt(entries, previousTotal, computedAt, normalizeDeleted(deletedSchools), 0);
    }

    private static java.util.Set<String> normalizeDeleted(java.util.Set<String> deletedSchools) {
        var result = new java.util.HashSet<String>();
        Instant now = Instant.now();
        if (deletedSchools != null) {
            for (String school : deletedSchools) {
                String key = normalize(school);
                if (!key.isEmpty()) {
                    result.add(stampTombstone(key, now));
                }
            }
        }
        return result;
    }

    /** 墓碑写成「学校|创建时间毫秒」，兼容历史纯学校名（视为本次开始计时）。 */
    private static String stampTombstone(String raw, Instant now) {
        String school = normalize(tombstoneSchool(raw));
        if (school.isEmpty()) {
            return "";
        }
        int sep = raw == null ? -1 : raw.lastIndexOf(TOMBSTONE_SEP);
        if (sep > 0) {
            String suffix = raw.substring(sep + 1);
            try {
                long millis = Long.parseLong(suffix);
                if (millis > 0) {
                    return school + TOMBSTONE_SEP + millis;
                }
            } catch (NumberFormatException ignored) {
                // 学校名本身含 |，按普通名字带当前时间戳处理
            }
        }
        return school + TOMBSTONE_SEP + now.toEpochMilli();
    }

    private static String tombstoneSchool(String raw) {
        if (raw == null) {
            return "";
        }
        int sep = raw.lastIndexOf(TOMBSTONE_SEP);
        if (sep > 0) {
            try {
                Long.parseLong(raw.substring(sep + 1));
                return normalize(raw.substring(0, sep));
            } catch (NumberFormatException ignored) {
                // 非时间戳后缀，整个字符串都是学校名
            }
        }
        return normalize(raw);
    }

    private static boolean tombstoneExpired(String raw, Instant now) {
        if (raw == null) {
            return true;
        }
        int sep = raw.lastIndexOf(TOMBSTONE_SEP);
        if (sep <= 0) {
            return false;
        }
        try {
            long millis = Long.parseLong(raw.substring(sep + 1));
            return now.isAfter(Instant.ofEpochMilli(millis).plus(TOMBSTONE_TTL));
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private Mono<Snapshot> saveAttempt(List<Entry> entries, long previousTotal,
                                       String computedAt, java.util.Set<String> deletedSchools,
                                       int attempt) {
        final String stamp = computedAt == null ? "" : computedAt;
        Instant now = Instant.now();
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(existing -> {
                var current = parse(existing.getData() == null
                    ? "" : existing.getData().getOrDefault("snapshot", ""));
                var tombstones = pruneExpired(unionTombstones(deletedSchools, current.tombstones(), now),
                    now);
                // 正常保存时本次显式带来的学校即「重新加入」，清除其墓碑（HALO-077/154/218）；
                // 冲突重试（attempt>0）不作清除，避免并发删除被复活。
                if (attempt == 0) {
                    tombstones = clearReAdded(entries, deletedSchools, tombstones);
                }
                var kept = withoutTombstones(entries, tombstones);
                var replaced = new Snapshot(List.copyOf(kept), sumOf(kept),
                    previousTotal, stamp, List.copyOf(tombstones));
                existing.setData(payloadOf(replaced));
                return client.update(existing).thenReturn(replaced);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var tombstones = pruneExpired(deletedSchools, now);
                var kept = withoutTombstones(entries, tombstones);
                var merged = new Snapshot(List.copyOf(kept), sumOf(kept), previousTotal, stamp,
                    List.copyOf(tombstones));
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(NAME);
                cm.setMetadata(metadata);
                cm.setData(payloadOf(merged));
                return client.create(cm).thenReturn(merged);
            }))
            .onErrorResume(error -> isConflict(error) && attempt < 3
                ? Mono.delay(Duration.ofMillis(150L * (attempt + 1)))
                    .then(client.fetch(ConfigMap.class, NAME)
                        .map(cm -> parse(cm.getData() == null ? "" : cm.getData().getOrDefault("snapshot", "")))
                        .flatMap(latest -> {
                            var tombstones = pruneExpired(
                                unionTombstones(deletedSchools, latest.tombstones(), Instant.now()),
                                Instant.now());
                            var merged = mergeBySchool(entries, latest.entries(), tombstones);
                            // previousTotal 取远端值，避免用本地过期值覆盖动画基准（HALO-218）
                            long previous = latest.previousTotal() > 0
                                ? latest.previousTotal() : previousTotal;
                            return saveAttempt(merged, previous, computedAt, tombstones, attempt + 1);
                        }))
                : Mono.error(error));
    }

    private static java.util.Set<String> unionTombstones(java.util.Set<String> deleted,
                                                          List<String> stored, Instant now) {
        var result = new java.util.HashSet<String>();
        if (deleted != null) {
            for (String school : deleted) {
                String key = stampTombstone(school, now);
                if (!key.isEmpty()) {
                    result.add(key);
                }
            }
        }
        if (stored != null) {
            for (String school : stored) {
                String key = stampTombstone(school, now);
                if (!key.isEmpty()) {
                    result.add(key);
                }
            }
        }
        return result;
    }

    static java.util.Set<String> pruneExpired(java.util.Set<String> tombstones, Instant now) {
        var result = new java.util.HashSet<String>();
        for (String tombstone : tombstones) {
            if (!tombstoneExpired(tombstone, now)) {
                result.add(tombstone);
            }
        }
        return result;
    }

    private static java.util.Set<String> clearReAdded(List<Entry> entries,
                                                       java.util.Set<String> deletedSchools,
                                                       java.util.Set<String> tombstones) {
        var active = new java.util.HashSet<String>();
        if (entries != null) {
            for (Entry entry : entries) {
                if (entry != null && entry.school() != null) {
                    active.add(normalize(entry.school()));
                }
            }
        }
        var removed = new java.util.HashSet<String>();
        if (deletedSchools != null) {
            for (String school : deletedSchools) {
                removed.add(tombstoneSchool(school));
            }
        }
        var kept = new java.util.HashSet<String>();
        for (String tombstone : tombstones) {
            String school = tombstoneSchool(tombstone);
            if (active.contains(school) && !removed.contains(school)) {
                continue;
            }
            kept.add(tombstone);
        }
        return kept;
    }

    private static List<Entry> withoutTombstones(List<Entry> entries,
                                                 java.util.Set<String> tombstones) {
        var schools = new java.util.HashSet<String>();
        for (String tombstone : tombstones) {
            schools.add(tombstoneSchool(tombstone));
        }
        return entries.stream()
            .filter(entry -> entry == null || entry.school() == null
                || !schools.contains(normalize(entry.school())))
            .toList();
    }

    public static List<Entry> mergeBySchool(List<Entry> local, List<Entry> remote) {
        return mergeBySchool(local, remote, java.util.Set.of());
    }

    /**
     * 仅在写冲突（409）时按学校合并「本次结果」与「并发写入的最新快照」，
     * 尊重删除墓碑（{@code deletedSchools} 中的学校绝不复活），其余按 updatedAt 取新
     * （HALO-077/154/218/056）。无冲突的正常保存仍维持完整 replace 语义。
     */
    public static List<Entry> mergeBySchool(List<Entry> local, List<Entry> remote,
                                            java.util.Set<String> deletedSchools) {
        var tombstones = new java.util.HashSet<String>();
        if (deletedSchools != null) {
            for (String school : deletedSchools) {
                String key = tombstoneSchool(school);
                if (!key.isEmpty()) {
                    tombstones.add(key);
                }
            }
        }
        var merged = new LinkedHashMap<String, Entry>();
        for (var entry : local) {
            if (entry != null && entry.school() != null) {
                merged.put(normalize(entry.school()), entry);
            }
        }
        for (var entry : remote) {
            if (entry == null || entry.school() == null) {
                continue;
            }
            String key = normalize(entry.school());
            if (tombstones.contains(key)) {
                continue;
            }
            var current = merged.get(key);
            if (current == null || isNewer(entry, current)) {
                merged.put(key, entry);
            }
        }
        return List.copyOf(merged.values());
    }

    private static boolean isNewer(Entry candidate, Entry current) {
        String a = candidate.updatedAt() == null ? "" : candidate.updatedAt();
        String b = current.updatedAt() == null ? "" : current.updatedAt();
        return a.compareTo(b) > 0;
    }

    private Map<String, String> payloadOf(Snapshot snapshot) {
        try {
            var payload = new LinkedHashMap<String, String>();
            payload.put("snapshot", MAPPER.writeValueAsString(snapshot));
            // 墓碑独立字段便于运维与兼容旧快照（HALO-077/154/218）
            payload.put("tombstones", MAPPER.writeValueAsString(snapshot.tombstones()));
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
