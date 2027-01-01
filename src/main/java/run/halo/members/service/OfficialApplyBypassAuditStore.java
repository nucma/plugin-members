package run.halo.members.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 官方直通密码审计落库：把爆破失败、IP 锁定与成功记录写进 ConfigMap，
 * 使管理员可在后台查询历史审计，而不只依赖易丢失的内存日志（HALO-048）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OfficialApplyBypassAuditStore {

    public static final String NAME = "plugin-members-official-bypass-audit";
    private static final String KEY = "events";
    private static final int MAX_EVENTS = 200;

    private final ReactiveExtensionClient client;

    @PostConstruct
    public void register() {
        OfficialApplyBypass.setAuditSink(this::append);
    }

    @PreDestroy
    public void unregister() {
        OfficialApplyBypass.setAuditSink(null);
    }

    /** 后台查询已落库审计（ConfigMap 缺失时回退当前进程内存快照）。 */
    public Mono<java.util.List<String>> loadEvents() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> {
                String raw = cm.getData() == null ? "" : cm.getData().getOrDefault(KEY, "");
                var events = new ArrayList<String>();
                for (String line : raw.split("\\R")) {
                    if (!line.isBlank()) {
                        events.add(line);
                    }
                }
                return java.util.List.copyOf(events);
            })
            .defaultIfEmpty(OfficialApplyBypass.recentAuditEvents());
    }

    private void append(String event) {
        try {
            save(event).timeout(Duration.ofSeconds(5)).block(Duration.ofSeconds(6));
        } catch (Exception error) {
            log.warn("官方直通密码审计落库失败: {}", error.toString());
        }
    }

    private Mono<Void> save(String event) {
        return client.fetch(ConfigMap.class, NAME)
            .flatMap(existing -> {
                var lines = new ArrayList<String>(eventsOf(existing));
                lines.add(event);
                while (lines.size() > MAX_EVENTS) {
                    lines.remove(0);
                }
                existing.setData(Map.of(KEY, String.join("\n", lines)));
                return client.update(existing).then();
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(NAME);
                cm.setMetadata(metadata);
                cm.setData(Map.of(KEY, event));
                return client.create(cm).then();
            }));
    }

    private static java.util.List<String> eventsOf(ConfigMap cm) {
        String raw = cm.getData() == null ? "" : cm.getData().getOrDefault(KEY, "");
        var events = new ArrayList<String>();
        for (String line : raw.split("\\R")) {
            if (!line.isBlank()) {
                events.add(line);
            }
        }
        return events;
    }
}
