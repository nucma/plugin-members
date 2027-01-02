package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.exception.ProblemResponses;
import run.halo.members.utils.AvatarProxyUrl;

/**
 * 头像代理端点（匿名可读）。
 * <p>
 * 成员页「保存工作证」要把头像画进画布再导出 PNG，而 QQ 头像 CDN 不返回 CORS 头：
 * {@code <img>} 能正常显示，{@code fetch} 与画布绘制都会被浏览器拒绝，
 * 导出图上的头像位置就只剩一个占位字母。这个端点把头像以同源地址取回来，
 * 让前端拿到可以直接绘制、不会污染画布的图片字节。
 * <p>
 * 地址走 {@link AvatarProxyUrl} 白名单（仅 QQ 头像的固定主机与路径），
 * 不跟随跳转、限制体积与超时，避免匿名接口被当成 SSRF 跳板。
 */
@Slf4j
@Component
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class AvatarProxyEndpoint implements CustomEndpoint {

    /** 单张头像的体积上限：QQ 头像 640px 版本通常 30–90KB。 */
    private static final int MAX_BYTES = 3 * 1024 * 1024;

    /** 上游连不上就尽快失败，别把「保存工作证」的按钮一直挂在生成中。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /** 头像基本不变，缓存半小时；条数封顶避免被不同 QQ 号刷爆内存。 */
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final long CACHE_TTL_MS = 30 * 60 * 1000L;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private final Map<String, CachedAvatar> cache = new ConcurrentHashMap<>();

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/AvatarProxy";
        return route()
            .GET("/plugins/PluginMembers/avatar", this::avatar,
                builder -> builder.operationId("GetMemberAvatar")
                    .description("""
                        代理 QQ 头像，供前台画布导出工作证图片使用（匿名可读）。
                        只接受 QQ 头像 CDN 的固定地址。
                        """)
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    /** 单 IP 回源上限提高到 1200/分，真正的上游压力由 16 并发闸门与单飞合并兜底，NAT 冷缓存成员墙不再误伤（HALO-193）。 */
    private static final int RATE_LIMIT_PER_MINUTE = 1200;
    private static final int MAX_RATE_KEYS = 4000;
    private final java.util.Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();

    private static final class RateWindow {
        private long start = System.currentTimeMillis();
        private long lastAccess = start;
        private int count;

        synchronized boolean tryAcquire(int limit) {
            long now = System.currentTimeMillis();
            if (now - start >= 60_000L) {
                start = now;
                count = 0;
            }
            lastAccess = now;
            if (count >= limit) {
                return false;
            }
            count++;
            return true;
        }

        synchronized long start() {
            return start;
        }

        synchronized long lastAccess() {
            return lastAccess;
        }
    }

    /**
     * 限流只针对回源（缓存未命中）请求：成员墙一屏几十个头像、NAT 共用出口时，
     * 缓存命中也计数会把正常浏览打成 429（HALO-193）。缓存命中的响应由本地缓存直接返回，
     * 不会放大上游请求。表满时优先清理过期窗口；活跃窗口确实占满时降级为共享溢出桶
     * （仍受全局 16 并发闸门约束），而不是拒绝新 IP（HALO-193）。
     */
    private boolean rateAllowed(String clientIp, int limit) {
        if (!rateWindows.containsKey(clientIp) && rateWindows.size() >= MAX_RATE_KEYS) {
            long now = System.currentTimeMillis();
            rateWindows.entrySet().removeIf(e ->
                e.getValue() == null || now - e.getValue().start() >= 60_000L);
        }
        if (!rateWindows.containsKey(clientIp) && rateWindows.size() >= MAX_RATE_KEYS) {
            // 表满时按 /24 粗粒度分桶，避免所有新 IP 共享一个溢出桶被单方打满（HALO-337）
            String key = "__overflow__:" + coarseSubnet(clientIp);
            return rateWindows.computeIfAbsent(key, ignored -> new RateWindow())
                .tryAcquire(limit);
        }
        return rateWindows.computeIfAbsent(clientIp, ignored -> new RateWindow())
            .tryAcquire(limit);
    }

    private static String coarseSubnet(String ip) {
        if (ip == null || ip.isBlank()) {
            return "unknown";
        }
        int lastDot = ip.lastIndexOf('.');
        return lastDot > 0 ? ip.substring(0, lastDot) : ip;
    }

    /** 同时回源并发上限，避免突发流量把上游连接与线程打满（HALO-061）。 */
    private static final int MAX_CONCURRENT_FETCHES = 16;
    private final java.util.concurrent.Semaphore upstreamPermits =
        new java.util.concurrent.Semaphore(MAX_CONCURRENT_FETCHES);

    /** 同头像并发冷请求合并（single-flight），只回源一次（HALO-224/246）。 */
    private final java.util.Map<String, java.util.concurrent.CompletableFuture<CachedAvatar>> inFlight =
        new ConcurrentHashMap<>();
    private final java.util.Map<String, Long> flightStartedAt = new ConcurrentHashMap<>();
    /** 首领 flight 兜底 TTL：任何异常残留也在 15 秒后清除，杜绝永久挂死（HALO-224/246）。 */
    private static final long FLIGHT_TTL_MS = 15_000L;

    private void sweepExpiredFlights() {
        long now = System.currentTimeMillis();
        flightStartedAt.entrySet().removeIf(entry -> {
            if (now - entry.getValue() < FLIGHT_TTL_MS) {
                return false;
            }
            var future = inFlight.remove(entry.getKey());
            if (future != null && !future.isDone()) {
                future.completeExceptionally(new java.util.concurrent.TimeoutException("头像首领超时清理"));
            }
            return true;
        });
    }

    /** 等待首领回源的超时：首领被取消也不会让等待者永久挂死（HALO-246）。 */
    private static final Duration FOLLOWER_TIMEOUT = Duration.ofSeconds(7);

    private static final class RateLimitedLeader extends RuntimeException {
        private final boolean busy;

        RateLimitedLeader(boolean busy) {
            this.busy = busy;
        }
    }

    private Mono<ServerResponse> avatar(ServerRequest request) {
        URI target = AvatarProxyUrl.resolve(request.queryParam("url").orElse("")).orElse(null);
        if (target == null) {
            return ProblemResponses.problem(HttpStatus.BAD_REQUEST, "invalid-avatar-request",
                "头像地址无效", "头像地址不在允许范围内");
        }
        // 未知参数/异常取值不进缓存也不读缓存，避免不同头像复用同一条目串图（HALO-194）
        var optionalCacheKey = AvatarProxyUrl.cacheKey(target);
        String cacheKey = optionalCacheKey.orElse(null);
        if (cacheKey != null) {
            CachedAvatar cached = cache.get(cacheKey);
            if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
                return respond(cached);
            }
        }
        String flightKey = AvatarProxyUrl.flightKey(target);
        String clientIp = run.halo.members.utils.RequestUtils.getClientIP(request);
        // 未知参数永不缓存，随机参数每次都会成为新首领；按更严的限流阈值降级，避免放大回源（HALO-337）
        int rateLimit = cacheKey == null ? 60 : RATE_LIMIT_PER_MINUTE;
        // 全部首领状态移入 Mono.defer：未订阅的 Mono 不创建 flight/许可，杜绝泄漏（HALO-224/246）
        return Mono.defer(() -> {
            sweepExpiredFlights();
            java.util.concurrent.CompletableFuture<CachedAvatar>[] leader =
                new java.util.concurrent.CompletableFuture[1];
            var flight = inFlight.computeIfAbsent(flightKey, key -> {
                leader[0] = new java.util.concurrent.CompletableFuture<>();
                flightStartedAt.put(key, System.currentTimeMillis());
                return leader[0];
            });
            if (leader[0] == null) {
                // Mono.fromFuture(flight, false)：follower 超时/断开不取消共享 future，
                // 其余等待者仍能正常拿到首领回源结果（HALO-224/246/299）
                return Mono.fromFuture(flight, false)
                    .timeout(FOLLOWER_TIMEOUT)
                    .flatMap(this::respond)
                    .onErrorResume(error -> {
                        if (error instanceof RateLimitedLeader limited) {
                            return ProblemResponses.problem(HttpStatus.TOO_MANY_REQUESTS,
                                "too-many-requests", "请求过于频繁",
                                limited.busy ? "头像服务繁忙，请稍后再试" : "头像请求过于频繁，请稍后再试");
                        }
                        return ProblemResponses.problem(HttpStatus.BAD_GATEWAY, "avatar-unavailable",
                            "头像获取失败", "头像获取失败，请稍后重试");
                    });
            }
            if (!rateAllowed(clientIp, rateLimit)) {
                finishFlight(flightKey, flight, new RateLimitedLeader(false));
                return ProblemResponses.problem(HttpStatus.TOO_MANY_REQUESTS, "too-many-requests",
                    "请求过于频繁", "头像请求过于频繁，请稍后再试");
            }
            if (!upstreamPermits.tryAcquire()) {
                finishFlight(flightKey, flight, new RateLimitedLeader(true));
                return ProblemResponses.problem(HttpStatus.TOO_MANY_REQUESTS, "too-many-requests",
                    "请求过于频繁", "头像服务繁忙，请稍后再试");
            }
            Mono<ServerResponse> leaderResponse = fetch(target)
                .doOnNext(avatar -> {
                    if (cacheKey != null) {
                        remember(cacheKey, avatar);
                    }
                })
                .flatMap(avatar -> {
                    finishFlight(flightKey, flight, null);
                    flight.complete(avatar);
                    return respond(avatar);
                })
                .onErrorResume(error -> {
                    log.warn("代理头像失败：{} - {}", target, error.getMessage());
                    finishFlight(flightKey, flight, error);
                    return ProblemResponses.problem(HttpStatus.BAD_GATEWAY, "avatar-unavailable",
                        "头像获取失败", "头像获取失败，请稍后重试");
                });
            // doFinally 挂在整个首领响应上：即使外层在 fetch 订阅前就取消，也能清理 inFlight 与并发许可，
            // 避免首领未订阅时 flight 泄漏（HALO-224/246）
            return leaderResponse.doFinally(signal -> {
                upstreamPermits.release();
                if (signal == reactor.core.publisher.SignalType.CANCEL) {
                    finishFlight(flightKey, flight, new java.util.concurrent.CancellationException(
                        "头像回源首领已取消"));
                }
            });
        });
    }

    private void finishFlight(String cacheKey,
        java.util.concurrent.CompletableFuture<CachedAvatar> flight, Throwable error) {
        inFlight.remove(cacheKey, flight);
        flightStartedAt.remove(cacheKey);
        if (error != null) {
            flight.completeExceptionally(error);
        }
    }

    private void remember(String key, CachedAvatar avatar) {
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            // 只淘汰最早过期的若干条，不整表 clear（清空会让缓存雪崩，全部请求落到上游）
            cache.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue().expiresAt()))
                .limit(Math.max(1, cache.size() - MAX_CACHE_ENTRIES + 32))
                .map(java.util.Map.Entry::getKey)
                .toList()
                .forEach(cache::remove);
        }
        cache.put(key, avatar);
    }

    private Mono<ServerResponse> respond(CachedAvatar avatar) {
        return ServerResponse.ok()
            .contentType(MediaType.parseMediaType(avatar.contentType()))
            .header("Cache-Control", "public, max-age=86400")
            .header("X-Content-Type-Options", "nosniff")
            .body(BodyInserters.fromValue(avatar.body()));
    }

    private Mono<CachedAvatar> fetch(URI uri) {
        return Mono.fromCallable(() -> {
                HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "image/*")
                    .header("User-Agent", "Halo-Members-Avatar-Proxy")
                    .GET()
                    .build();
                HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream body = response.body()) {
                    if (response.statusCode() != 200) {
                        throw new IOException("上游返回 " + response.statusCode());
                    }
                    String contentType = response.headers()
                        .firstValue("content-type")
                        .orElse("")
                        .toLowerCase(Locale.ROOT);
                    // 排除 svg：同源返回 svg 可在站点源下执行脚本（HALO-061）
                    if (!contentType.startsWith("image/") || contentType.contains("svg")) {
                        throw new IOException("上游返回的不是允许的位图类型：" + contentType);
                    }
                    long declared = response.headers()
                        .firstValueAsLong("content-length")
                        .orElse(-1L);
                    if (declared > MAX_BYTES) {
                        throw new IOException("头像超出体积上限：" + declared + " 字节");
                    }
                    byte[] bytes = readLimited(body);
                    return new CachedAvatar(bytes, contentType.split(";")[0].trim(),
                        System.currentTimeMillis() + CACHE_TTL_MS);
                }
            })
            .subscribeOn(Schedulers.boundedElastic());
    }

    /** 边读边限长，避免上游不声明 Content-Length 时把内存读爆。 */
    private static byte[] readLimited(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);
        byte[] chunk = new byte[16 * 1024];
        int read;
        int total = 0;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > MAX_BYTES) {
                throw new IOException("头像超出体积上限");
            }
            buffer.write(chunk, 0, read);
        }
        if (total == 0) {
            throw new IOException("头像内容为空");
        }
        return buffer.toByteArray();
    }

    private record CachedAvatar(byte[] body, String contentType, long expiresAt) {
    }
}
