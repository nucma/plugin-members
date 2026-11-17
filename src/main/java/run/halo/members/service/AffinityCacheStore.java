package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 学校关联分析结果的**持久化**缓存（存在 ConfigMap 里，重启不丢）。
 *
 * <p>为什么不再用内存里的 30 分钟 TTL：那种写法等于「谁来看就谁触发一次大模型」——
 * 缓存一过期的第一个访客就把模型调起来，人越多调得越勤，算力和账单都跟着访问量走。
 * 现在改成：分析只在**成员集合变化时**做一次（见 {@link AffinityRefresher}），
 * 前台每次读到的都是这份落盘结果，读一次不产生任何模型调用。</p>
 *
 * <p>键名：{@code plugin-members-affinity-cache}。字段：{@code schools}（换行分隔）、
 * {@code signature}（学校集合 + 分析维度的指纹）、{@code generatedAt}、{@code links}（JSON）。</p>
 *
 * @since 0.0.35
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AffinityCacheStore {

    public static final String NAME = "plugin-members-affinity-cache";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;

    /** 一份落盘快照；{@code links} 为 null 表示「还没有分析过」 */
    public record Snapshot(List<String> schools, String signature, String generatedAt,
                           JsonNode links) {
    }

    public Mono<Snapshot> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> {
                var data = cm.getData();
                if (data == null) {
                    return new Snapshot(List.of(), "", "", null);
                }
                var schools = new ArrayList<String>();
                var rawSchools = data.getOrDefault("schools", "");
                for (var line : rawSchools.split("\n")) {
                    if (!line.isBlank()) {
                        schools.add(line.trim());
                    }
                }
                JsonNode links = null;
                var rawLinks = data.getOrDefault("links", "");
                if (!rawLinks.isBlank()) {
                    try {
                        links = MAPPER.readTree(rawLinks);
                    } catch (Exception e) {
                        log.warn("[affinity] 缓存里的 links 解析失败，按空处理: {}", e.getMessage());
                    }
                }
                return new Snapshot(schools, data.getOrDefault("signature", ""),
                    data.getOrDefault("generatedAt", ""), links);
            })
            .defaultIfEmpty(new Snapshot(List.of(), "", "", null));
    }

    /**
     * 写入快照。用 {@code fetch → update / create} 而不是 upsert：
     * Halo 的 ConfigMap 走乐观锁，先取一次 resourceVersion 再改才不会撞 409。
     */
    public Mono<Snapshot> save(List<String> schools, String signature, List<?> links) {
        var generatedAt = Instant.now().toString();
        String linksJson;
        try {
            linksJson = MAPPER.writeValueAsString(links == null ? List.of() : links);
        } catch (Exception e) {
            return Mono.error(e);
        }
        var payload = new LinkedHashMap<String, String>();
        payload.put("schools", String.join("\n", schools));
        payload.put("signature", signature);
        payload.put("generatedAt", generatedAt);
        payload.put("links", linksJson);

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
            .map(cm -> new Snapshot(schools, signature, generatedAt,
                MAPPER.valueToTree(links == null ? List.of() : links)));
    }

    public Mono<Void> clear() {
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(client::delete)
            .then();
    }

    /**
     * 指纹：学校集合（排序后）+ 分析维度 + 条数上限。
     * 任何一个变了就说明缓存过期；只是有人点开页面不算变化，不会触发重算。
     */
    public static String signatureOf(List<String> schools, List<String> aspects, int maxLinks) {
        var sorted = schools.stream().sorted().collect(Collectors.joining("|"));
        var raw = sorted + "#" + String.join(",", aspects) + "#" + maxLinks;
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes("UTF-8"));
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /** 给响应体用的 meta：把「有没有分析过、什么时候分析的」如实告诉前台 */
    public static Map<String, Object> metaOf(Snapshot snapshot, int schoolCount,
                                             List<String> aspects, int maxLinks) {
        var meta = new LinkedHashMap<String, Object>();
        meta.put("schoolCount", schoolCount);
        meta.put("aspects", aspects);
        meta.put("maxLinks", maxLinks);
        meta.put("cached", snapshot != null && snapshot.links() != null);
        if (snapshot != null && !snapshot.generatedAt().isBlank()) {
            meta.put("generatedAt", snapshot.generatedAt());
        }
        return meta;
    }
}
