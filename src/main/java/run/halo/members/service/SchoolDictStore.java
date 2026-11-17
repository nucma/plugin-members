package run.halo.members.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.service.SchoolDictService.Entry;

/**
 * 学校字典的**持久化**存储（ConfigMap {@code plugin-members-school-dict}）。
 *
 * <p>成员手填的校名千奇百怪（「重庆南开」/「重庆市南开中学校」/「南开中学」），
 * 所以查找走和主题一样的规范化：去空白与间隔号、去「重庆市 / 重庆」头、去「学校」尾，
 * 再做别名表命中。规范化只用于**索引**，写回与展示一律用规范名。</p>
 *
 * <p>不做模糊匹配：「育才」这类字头会把龙水湖育才和育才中学并成一所，
 * 宁可查不到（这所学校不参与地缘层）也不能画错线。</p>
 *
 * @since 0.0.36
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SchoolDictStore {

    public static final String NAME = "plugin-members-school-dict";
    /** 允许人工在 ConfigMap 里加字段（备注、待核标记），所以不能因为「多了个键」就整份判废。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** ConfigMap 单条 value 有长度上限，留足余量，超出就不再接纳新条目 */
    private static final int MAX_ENTRIES = 200;

    private final ReactiveExtensionClient client;

    /**
     * 一份字典快照。
     *
     * @param entries 已收录的学校
     * @param unknown 模型明确认不出来的校名：记下来就不再反复问，否则每轮防抖都要为同一所
     *                「查无此校」白烧一次算力
     */
    public record Dict(List<Entry> entries, List<String> unknown) {
    }

    /** 字典全量；解析失败按空字典处理（下次刷新会重新补全） */
    public Mono<Dict> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(configMap -> read(configMap.getData()))
            .defaultIfEmpty(new Dict(List.of(), List.of()));
    }

    private static Dict read(Map<String, String> data) {
        var unknown = new ArrayList<String>();
        if (data == null) {
            return new Dict(List.of(), unknown);
        }
        for (var line : data.getOrDefault("unknown", "").split("\n")) {
            if (!line.isBlank()) {
                unknown.add(line.trim());
            }
        }
        var raw = data.getOrDefault("entries", "");
        if (raw.isBlank()) {
            return new Dict(List.of(), unknown);
        }
        try {
            List<Entry> entries = MAPPER.readValue(raw, new TypeReference<>() {
            });
            var out = new ArrayList<Entry>(entries.size());
            for (Entry entry : entries) {
                if (entry != null && entry.name() != null && !entry.name().isBlank()) {
                    out.add(entry);
                }
            }
            return new Dict(out, unknown);
        } catch (Exception error) {
            log.warn("[school-dict] 字典解析失败，按空字典处理: {}", error.toString());
            return new Dict(List.of(), unknown);
        }
    }

    /** 整体写回（追加 / 覆盖都先合并成完整列表再调用）；返回写入后的全量条目。 */
    public Mono<List<Entry>> saveAll(List<Entry> entries, List<String> unknown) {
        var payload = new LinkedHashMap<String, String>();
        String json;
        try {
            json = MAPPER.writeValueAsString(entries.size() > MAX_ENTRIES
                ? entries.subList(0, MAX_ENTRIES) : entries);
        } catch (Exception error) {
            return Mono.error(error);
        }
        payload.put("entries", json);
        payload.put("unknown", String.join("\n", unknown == null ? List.of() : unknown));
        payload.put("updated", java.time.Instant.now().toString());
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(existing -> {
                existing.setData(payload);
                return client.update(existing);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var configMap = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(NAME);
                configMap.setMetadata(metadata);
                configMap.setData(payload);
                return client.create(configMap);
            }))
            .thenReturn(entries);
    }

    /**
     * 按校名查一条字典。命中规则与主题 {@code schools.js} 保持一致，
     * 免得两边对同一批学校给出不同的地缘判断。
     */
    public static Entry find(List<Entry> entries, String school) {
        if (entries == null || school == null || school.isBlank()) {
            return null;
        }
        var index = indexBy(entries);
        var key = normalize(school);
        if (key.isEmpty()) {
            return null;
        }
        var hit = index.get(key);
        if (hit != null) {
            return hit;
        }
        hit = index.get(key + "学校");
        if (hit != null) {
            return hit;
        }
        if (key.endsWith("学校") && key.length() > 2) {
            return index.get(key.substring(0, key.length() - 2));
        }
        return null;
    }

    private static Map<String, Entry> indexBy(List<Entry> entries) {
        var index = new LinkedHashMap<String, Entry>();
        for (Entry entry : entries) {
            put(index, entry.name(), entry);
            if (entry.alias() != null) {
                entry.alias().forEach(one -> put(index, one, entry));
            }
        }
        return index;
    }

    private static void put(Map<String, Entry> index, String name, Entry entry) {
        var key = normalize(name);
        if (!key.isEmpty()) {
            index.putIfAbsent(key, entry);
        }
    }

    /** 规范化：去空白与间隔号、去「重庆市 / 重庆」头、去成句时的「学校」尾。 */
    public static String normalize(String name) {
        if (name == null) {
            return "";
        }
        var text = name.replaceAll("[\\s　·・]", "");
        if (text.startsWith("重庆市")) {
            text = text.substring(3);
        } else if (text.startsWith("重庆")) {
            text = text.substring(2);
        }
        if (text.endsWith("学校") && text.length() > 4) {
            text = text.substring(0, text.length() - 2);
        }
        return text;
    }
}
