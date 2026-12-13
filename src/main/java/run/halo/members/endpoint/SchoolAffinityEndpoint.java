package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.members.service.AffinityCacheStore;
import run.halo.members.service.AffinityIncrementalService;
import run.halo.members.service.AffinityRefresher;
import run.halo.members.service.ManualLinkStore;
import run.halo.members.service.SchoolAffinityService;
import run.halo.members.service.SchoolGroupStore;
import run.halo.members.service.SchoolDictRefresher;
import run.halo.members.service.SettingConfigMember;

/**
 * 成员星球视图的数据接口：**只读**已经算好的学校关联，不做实时分析。
 *
 * <p>分析时机（0.0.35 起）：成员审批通过 / 学校集合变化时由 {@link AffinityRefresher}
 * 跑一次，结果落进 ConfigMap（{@link AffinityCacheStore}）。前台每次打开关系网读的都是
 * 这份缓存，读一次不产生任何大模型调用 —— 旧的 30 分钟 TTL 写法会让「缓存过期的第一个
 * 访客」触发一次全量分析，访问量越大调用越频繁。</p>
 *
 * <p>响应结构：</p>
 * <ul>
 *   <li>{@code enabled}：后台是否开启该能力</li>
 *   <li>{@code reason}：没有连线时的原因（disabled-by-admin / ai-unavailable / pending /
 *       not-enough-schools）</li>
 *   <li>{@code links}：关联边，含 a、b、strength、category、reason 等前台渲染字段</li>
 *   <li>{@code meta}：分析维度、学校数、连线上限、生成时间，便于前台如实展示「分析口径」</li>
 * </ul>
 *
 * @since 1.15.0
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SchoolAffinityEndpoint implements CustomEndpoint {

    private final ObjectProvider<SchoolAffinityService> affinityService;
    private final SettingConfigMember settingConfigMember;
    private final AffinityRefresher refresher;
    private final AffinityIncrementalService incremental;
    private final SchoolDictRefresher schoolDict;
    private final ManualLinkStore manualLinks;
    private final SchoolGroupStore schoolGroups;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberSchoolAffinity";
        return route()
            .GET("/plugins/PluginMembers/school-affinity", this::getAffinity,
                builder -> builder.operationId("GetSchoolAffinity")
                    .description("读取成员所属学校之间的关联（分析结果由后台在成员变化时预先算好）")
                    .tag(tag))
            .POST("/plugins/PluginMembers/school-affinity/refresh", this::refresh,
                builder -> builder.operationId("RefreshSchoolAffinity")
                    .description("管理员手动全量重算一次（会清空增量层）")
                    .tag(tag))
            .POST("/plugins/PluginMembers/school-affinity/refresh-member", this::refreshMember,
                builder -> builder.operationId("RefreshMemberSchoolAffinity")
                    .description("管理员手动重算某个成员与其他成员的关系")
                    .tag(tag))
            .GET("/plugins/PluginMembers/school-affinity/tasks", this::tasks,
                builder -> builder.operationId("ListSchoolAffinityTasks")
                    .description("读取增量任务状态（待算 / 跑中 / 成功 / 失败）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> getAffinity(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isAffinityEnabled()) {
                    return Mono.just(body(false, "disabled-by-admin", List.of(), null, List.of()));
                }
                if (affinityService.getIfAvailable() == null) {
                    return Mono.just(body(false, "ai-unavailable", List.of(), null, List.of()));
                }
                var aspects = config.effectiveAffinityAspects();
                var maxLinks = config.effectiveAffinityMaxLinks();

                // 读缓存的路上顺手比对一次指纹：学校集合变了就在后台补算，
                // 但这次请求照旧返回手上这份（陈旧一点也比让访客干等 30 秒 AI 强）。
                return refresher.snapshotOrSchedule(aspects, maxLinks)
                    .flatMap(incremental::merge)
                    .flatMap(snapshot -> Mono.zip(schoolsOf(snapshot.schools()),
                            incremental.summary())
                        .map(pair -> {
                            var meta = AffinityCacheStore.metaOf(snapshot,
                                snapshot.schools().size(), aspects, maxLinks);
                            meta.put("incremental", pair.getT2());
                            if (snapshot.links() == null || snapshot.links().isEmpty()) {
                                return body(true, reasonOf(), List.of(), meta, pair.getT1());
                            }
                            return body(true, null, snapshot.links(), meta, pair.getT1());
                        }));
            })
            .onErrorResume(e -> {
                log.warn("[affinity] 读取关联缓存失败: {}", e.toString());
                return Mono.just(body(false, "ai-unavailable", List.of(), null, List.of()));
            })
            .flatMap(this::withManualLinks)
            .flatMap(this::json);
    }

    /** 把后台手动关联与人工集团归属并进响应：前台一次请求就能同时拿到 AI 结果和人工名单。 */
    private Mono<Map<String, Object>> withManualLinks(Map<String, Object> body) {
        return manualLinks.load()
            .flatMap(links -> {
                body.put("manualLinks", links);
                return schoolGroups.load().map(groups -> {
                    body.put("manualGroups", groups);
                    return body;
                });
            });
    }

    /** 手动刷新：仅登录用户可用（后台按钮 / MCP）。匿名请求一律 403。 */
    private Mono<ServerResponse> refresh(ServerRequest request) {
        return authenticated(request)
            .flatMap(principal -> settingConfigMember.getBasicConfig())
            .flatMap(config -> {
                if (!config.isAffinityEnabled()) {
                    return json(body(false, "disabled-by-admin", List.of(), null, List.of()));
                }
                if (affinityService.getIfAvailable() == null) {
                    return json(body(false, "ai-unavailable", List.of(), null, List.of()));
                }
                var aspects = config.effectiveAffinityAspects();
                var maxLinks = config.effectiveAffinityMaxLinks();
                return refresher.refresh(true, aspects, maxLinks)
                    .timeout(Duration.ofSeconds(90))
                    .flatMap(snapshot -> schoolsOf(snapshot.schools()).map(entries -> body(true,
                        // 手动刷新必须如实报错：模型没配 / 调用失败时 refresher 会保留上一份缓存，
                        // 若这里仍返回 reason=null，后台按钮就会把「没跑通」显示成「已完成」。
                        snapshot.links() == null ? reasonOf()
                            : (refresher.coolingDown() ? "ai-failed" : null),
                        snapshot.links() == null ? List.of() : snapshot.links(),
                        AffinityCacheStore.metaOf(snapshot, snapshot.schools().size(),
                            aspects, maxLinks), entries)))
                    .flatMap(this::json);
            })
            .switchIfEmpty(json(body(false, "auth-required", List.of(), null, List.of())));
    }

    /** 管理员单人重算：按成员资源名取学校，也允许直接传学校名。 */
    private Mono<ServerResponse> refreshMember(ServerRequest request) {
        return authenticated(request)
            .flatMap(principal -> request.bodyToMono(Map.class)
                .defaultIfEmpty(Map.of())
                .flatMap(bodyMap -> incremental.refreshNow(
                    text(bodyMap.get("member")), text(bodyMap.get("school")))))
            .flatMap(this::json)
            .switchIfEmpty(json(forbidden()));
    }

    /** 管理员看增量任务列表；匿名请求 403 口径与全量刷新一致。 */
    private Mono<ServerResponse> tasks(ServerRequest request) {
        return authenticated(request)
            .flatMap(principal -> incremental.tasks())
            .flatMap(this::json)
            .switchIfEmpty(json(forbidden()));
    }

    /**
     * Halo 在匿名请求上也会放一个 principal，直接判非空等于没判。
     * 这里只按名字排除 anonymousUser：已登录用户的权威里可能同时带着匿名角色，
     * 按 ROLE_ANONYMOUS 过滤会把管理员一起挡掉。
     */
    private static Mono<? extends Principal> authenticated(ServerRequest request) {
        return request.principal()
            .filter(principal -> !"anonymousUser".equals(principal.getName()));
    }

    private static Map<String, Object> forbidden() {
        var map = new LinkedHashMap<String, Object>();
        map.put("enabled", false);
        map.put("reason", "auth-required");
        map.put("links", List.of());
        return map;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** 规范 §四 的 {@code schools[]}：本次参与分析的学校档案（后台字典，读不到就是空数组）。 */
    private Mono<List<Map<String, Object>>> schoolsOf(List<String> schools) {
        if (schools == null || schools.isEmpty()) {
            return Mono.just(List.of());
        }
        return schoolDict.peek(schools).map(dict -> {
            var seen = new LinkedHashSet<String>();
            var out = new ArrayList<Map<String, Object>>();
            for (var entry : dict.values()) {
                if (seen.add(entry.name())) {
                    out.add(entry.toMap());
                }
            }
            return out;
        });
    }

    /** 没有连线时给前台一个可展示的原因：正在算 / 上轮分析失败 */
    private String reasonOf() {
        return refresher.coolingDown() ? "ai-unavailable" : "pending";
    }

    private Map<String, Object> body(boolean enabled, String reason, Object links,
                                     Map<String, Object> meta, List<Map<String, Object>> schools) {
        var body = new LinkedHashMap<String, Object>();
        // version：字段口径版本。前台按它决定「能不能相信新字段」，规范改动时只需 +1。
        body.put("version", 1);
        body.put("enabled", enabled);
        body.put("generatedAt", java.time.Instant.now().toString());
        if (reason != null) {
            body.put("reason", reason);
        }
        body.put("links", links == null ? List.of() : links);
        body.put("schools", schools == null ? List.of() : schools);
        if (meta != null) {
            body.put("meta", meta);
        }
        return body;
    }

    private Mono<ServerResponse> json(Map<String, Object> body) {
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body);
    }
}
