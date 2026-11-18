package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.members.service.SchoolGroupStore;
import run.halo.members.service.SchoolGroupStore.Group;

/**
 * 后台人工集团归属表的读写接口。GET 匿名可读（前台关系网要用），POST 仅登录用户。
 *
 * @since 0.0.52
 */
@Component
@RequiredArgsConstructor
public class SchoolGroupEndpoint implements CustomEndpoint {

    private final SchoolGroupStore store;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberSchoolGroups";
        return route()
            .GET("/plugins/PluginMembers/school-groups", this::list,
                builder -> builder.operationId("GetSchoolGroups")
                    .description("读取后台人工维护的集团归属")
                    .tag(tag))
            .POST("/plugins/PluginMembers/school-groups", this::save,
                builder -> builder.operationId("SaveSchoolGroups")
                    .description("保存集团归属（覆盖式全量写入，需登录）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> list(ServerRequest request) {
        return store.load().flatMap(this::json);
    }

    private Mono<ServerResponse> save(ServerRequest request) {
        return authenticated(request)
            .flatMap(principal -> request.bodyToMono(Payload.class)
                .flatMap(payload -> store.save(payload.groups() == null ? List.of() : payload.groups()))
                .flatMap(this::json))
            .switchIfEmpty(ServerResponse.status(HttpStatus.FORBIDDEN).build());
    }

    private Mono<ServerResponse> json(List<Group> groups) {
        var body = new LinkedHashMap<String, Object>();
        body.put("groups", groups);
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body);
    }

    private static Mono<? extends Principal> authenticated(ServerRequest request) {
        return request.principal()
            .filter(principal -> !"anonymousUser".equals(principal.getName()));
    }

    /** 请求体：{ groups: [{ school, host, kind, note }, ...] } */
    public record Payload(List<Group> groups) {
    }
}
