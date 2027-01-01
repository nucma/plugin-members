package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.GroupVersion;
import run.halo.members.service.StudentCountService;

/**
 * 覆盖在校生的公开只读接口与管理员维护接口。
 *
 * <p>student-stats 匿名可读（首屏「覆盖在校生」统计用），只返回展示字段；
 * 其余三个管理端点必须登录。</p>
 *
 * @since 0.0.52
 */
@Component
@RequiredArgsConstructor
public class StudentCountEndpoint implements CustomEndpoint {

    private static final String VIEW_ROLE = "role-template-member-view";
    private static final String MANAGE_ROLE = "role-template-member-manage";

    private final StudentCountService service;
    private final RoleService roleService;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberStudentCount";
        return route()
            .GET("/plugins/PluginMembers/student-stats", this::stats,
                builder -> builder.operationId("GetStudentStats")
                    .description("读取覆盖在校生统计（按学校去重累加，匿名可读）")
                    .tag(tag))
            .GET("/plugins/PluginMembers/student-tasks", this::tasks,
                builder -> builder.operationId("ListStudentCountTasks")
                    .description("读取在校生计算任务（仅登录用户）")
                    .tag(tag))
            .POST("/plugins/PluginMembers/student-refresh", this::refresh,
                builder -> builder.operationId("RefreshStudentCount")
                    .description("重算某校 / 全部学校的在校生数（仅登录用户）")
                    .tag(tag))
            .POST("/plugins/PluginMembers/student-update", this::update,
                builder -> builder.operationId("UpdateStudentCount")
                    .description("管理员手工填写在校生数，并可切换回 AI 计算模式（仅登录用户）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> stats(ServerRequest request) {
        return service.stats().flatMap(this::json);
    }

    private Mono<ServerResponse> tasks(ServerRequest request) {
        return hasRole(request, VIEW_ROLE)
            .flatMap(granted -> granted
                ? service.tasks().flatMap(this::json)
                : denied());
    }

    private Mono<ServerResponse> refresh(ServerRequest request) {
        return hasRole(request, MANAGE_ROLE)
            .flatMap(granted -> granted
                ? request.bodyToMono(Map.class)
                    .defaultIfEmpty(Map.of())
                    .flatMap(body -> {
                        var school = text(body.get("school"));
                        return school.isEmpty() ? service.refreshAll()
                            : service.refreshNow("", school);
                    })
                    .flatMap(this::json)
                : denied());
    }

    private Mono<ServerResponse> update(ServerRequest request) {
        return hasRole(request, MANAGE_ROLE)
            .flatMap(granted -> granted
                ? request.bodyToMono(Map.class)
                    .defaultIfEmpty(Map.of())
                    .flatMap(body -> service.update(
                        text(body.get("school")),
                        number(body.get("count")),
                        text(body.get("mode")),
                        text(body.get("sourceTitle")),
                        text(body.get("sourceUrl")),
                        text(body.get("sourceDate"))))
                    .flatMap(this::json)
                : denied());
    }

    /** 与 MCP 工具一致的 RBAC 判定：内置超管放行，其余账号按角色模板及依赖关系判断。 */
    private Mono<Boolean> hasRole(ServerRequest request, String role) {
        return request.principal()
            .filter(principal -> !"anonymousUser".equals(principal.getName()))
            .flatMap(principal -> roleService.getRolesByUsername(principal.getName())
                .collect(Collectors.toSet()))
            .flatMap(names -> roleService.contains(names, Set.of(role)))
            .defaultIfEmpty(false);
    }

    private Mono<ServerResponse> denied() {
        return ServerResponse.status(HttpStatus.FORBIDDEN)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(forbidden());
    }

    private Mono<ServerResponse> json(Object body) {
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body);
    }

    private static Map<String, Object> forbidden() {
        var map = new LinkedHashMap<String, Object>();
        map.put("accepted", false);
        map.put("reason", "forbidden");
        return map;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int number(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (Exception e) {
            return -1;
        }
    }
}
