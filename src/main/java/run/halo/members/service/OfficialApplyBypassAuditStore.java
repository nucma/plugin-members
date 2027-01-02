package run.halo.members.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 官方直通密码审计落库：把爆破失败、IP 锁定与成功记录写进 ConfigMap，
 * 使管理员可在后台查询历史审计，而不只依赖易丢失的内存日志（HALO-048）。
 *
 * <p>写入由独立有界弹性工作线程串行消费，绝不在响应式事件循环上 block()；
 * 遇到 409 版本冲突时重新读取 ConfigMap 并重试（HALO-296）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OfficialApplyBypassAuditStore {

    public static final String NAME = "plugin-members-official-bypass-audit";
    private static final String KEY = "events";
    private static final int MAX_EVENTS = 1000;
    private static final int MAX_PENDING = 1000;

    private final ReactiveExtensionClient client;
    private final Queue<String> pending = new ConcurrentLinkedQueue<>();
    private final reactor.core.scheduler.Scheduler.Worker writer =
        Schedulers.boundedElastic().createWorker();
    private volatile boolean closed;

    @PostConstruct
    public void register() {
        OfficialApplyBypass.setAuditSink(this::enqueue);
    }

    @PreDestroy
    public void unregister() {
        closed = true;
        OfficialApplyBypass.setAuditSink(null);
        // 停用前排空尚未落库的审计 pending，不丢爆破记录（HALO-073）
        try {
            drain();
        } catch (Exception error) {
            log.warn("官方直通密码审计停用排空失败: {}", error.toString());
        }
        writer.dispose();
    }

    /** 后台查询已落库审计（ConfigMap 缺失时回退当前进程内存快照）。 */
    public Mono<List<String>> loadEvents() {
        return client.fetch(ConfigMap.class, NAME)
            .map(cm -> List.copyOf(eventsOf(cm)))
            .defaultIfEmpty(OfficialApplyBypass.recentAuditEvents());
    }

    /** 异步入队：调用方（可能是非阻塞线程）永不阻塞、永不抛错。 */
    private void enqueue(String event) {
        if (closed) {
            return;
        }
        pending.add(event);
        while (pending.size() > MAX_PENDING) {
            // 队列满时优先淘汰普通失败事件，SUCCESS/锁定等关键审计不可被爆破挤掉（HALO-339）
            String evicted = pending.stream()
                .filter(line -> !line.contains("action=SUCCESS"))
                .findFirst()
                .orElse(null);
            if (evicted == null) {
                evicted = pending.peek();
            }
            if (evicted == null || !pending.remove(evicted)) {
                break;
            }
        }
        try {
            writer.schedule(this::drain);
        } catch (Exception error) {
            log.warn("官方直通密码审计调度失败: {}", error.toString());
        }
    }

    private void drain() {
        String event;
        while ((event = pending.poll()) != null) {
            try {
                save(event)
                    .retryWhen(Retry.backoff(3, Duration.ofMillis(150))
                        .filter(OfficialApplyBypassAuditStore::isRetryable))
                    .timeout(Duration.ofSeconds(8))
                    .block(Duration.ofSeconds(9));
            } catch (Exception error) {
                log.warn("官方直通密码审计落库失败: {}", error.toString());
            }
        }
    }

    private static boolean isRetryable(Throwable error) {
        if (error instanceof org.springframework.dao.OptimisticLockingFailureException) {
            return true;
        }
        String message = String.valueOf(error.getMessage());
        return message.contains("409") || message.toLowerCase(java.util.Locale.ROOT)
            .contains("conflict");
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

    private static List<String> eventsOf(ConfigMap cm) {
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
