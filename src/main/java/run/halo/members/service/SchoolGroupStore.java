package run.halo.members.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 后台人工维护的「学校 → 集团主办校」归属表。
 *
 * <p>这是集团关系的<b>可信来源</b>：前台据此画实线。AI 补全的学校字典里也有 group 字段，
 * 但那是模型推断、verified=false，只能画疑似标签，不能代替这张表。</p>
 *
 * <p>ConfigMap：{@code plugin-members-school-groups}，data.groups 为
 * {@code [{school, host, kind, note}]} 的 JSON 数组，覆盖式写入。</p>
 *
 * @since 0.0.52
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SchoolGroupStore {

    public static final String NAME = "plugin-members-school-groups";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;

    /** group：school 挂靠在 host 名下；kind 取 group-school / cloud-class / trusteeship。 */
    public record Group(String school, String host, String kind, String note) {
    }

    public Mono<List<Group>> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> parse(cm.getData() == null ? "" : cm.getData().getOrDefault("groups", "")))
            .defaultIfEmpty(List.of())
            .onErrorResume(e -> {
                log.warn("[school-groups] 读取配置失败，按空处理: {}", e.toString());
                return Mono.just(List.of());
            });
    }

    private List<Group> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<Group>>() {
            });
        } catch (Exception e) {
            log.warn("[school-groups] groups 解析失败，按空处理: {}", e.getMessage());
            return List.of();
        }
    }

    public Mono<List<Group>> save(List<Group> groups) {
        var safe = groups == null ? List.<Group>of() : groups;
        String json;
        try {
            json = MAPPER.writeValueAsString(safe);
        } catch (Exception e) {
            return Mono.error(e);
        }
        var payload = new LinkedHashMap<String, String>();
        payload.put("groups", json);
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
            .map(cm -> safe);
    }
}
