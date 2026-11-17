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
 * 后台手动配置的成员关联（ConfigMap 持久化，重启不丢）。
 *
 * <p>和 AI 分析缓存（{@link AffinityCacheStore}）分开存：AI 那份会被成员变化触发重算，
 * 手动配置只由管理员在「成员 → 关联配置」页显式读写，永远不会被覆盖。</p>
 *
 * <p>键名：{@code plugin-members-manual-links}，data.links 是一条条 {@code {a,b,strength,note}} 的
 * JSON 数组。a / b 是成员名或校名，strength 取值约 0.4（弱）/ 0.6（中）/ 0.85（强），
 * note 是管理员手填的关系说明（如「开展学校合作」），会显示在关系卡上；旧数据没有 note 时为空。</p>
 *
 * @since 0.0.37
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ManualLinkStore {

    public static final String NAME = "plugin-members-manual-links";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;

    /** 一条手动关联：a、b 是成员名或校名，strength 是 0-1 强度，note 是自定义关系说明。 */
    public record Link(String a, String b, double strength, String note) {
    }

    public Mono<List<Link>> load() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> parse(cm.getData() == null ? "" : cm.getData().getOrDefault("links", "")))
            .defaultIfEmpty(List.of())
            .onErrorResume(e -> {
                log.warn("[manual-links] 读取配置失败，按空处理: {}", e.toString());
                return Mono.just(List.of());
            });
    }

    private List<Link> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<Link>>() {
            });
        } catch (Exception e) {
            log.warn("[manual-links] links 解析失败，按空处理: {}", e.getMessage());
            return List.of();
        }
    }

    /** 写入全量列表（覆盖式）。fetch → update / create 走乐观锁，避免撞 409。 */
    public Mono<List<Link>> save(List<Link> links) {
        var safe = links == null ? List.<Link>of() : links;
        String json;
        try {
            json = MAPPER.writeValueAsString(safe);
        } catch (Exception e) {
            return Mono.error(e);
        }
        var payload = new LinkedHashMap<String, String>();
        payload.put("links", json);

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
