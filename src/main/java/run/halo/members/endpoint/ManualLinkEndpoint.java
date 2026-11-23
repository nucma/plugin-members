package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.members.service.ManualLinkStore;
import run.halo.members.service.ManualLinkStore.Link;

/**
 * 后台「成员 → 关联配置」页的读写接口。
 *
 * <p>GET 匿名可读（和 school-affinity 一样，前台关系网要用）；POST 必须登录，
 * 和 school-affinity/refresh 同一套拦截口径。保存是覆盖式全量写入。</p>
 *
 * @since 0.0.37
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ManualLinkEndpoint implements CustomEndpoint {

    private final ManualLinkStore store;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberManualLinks";
        return route()
            .GET("/plugins/PluginMembers/manual-links", this::list,
                builder -> builder.operationId("GetManualLinks")
                    .description("读取后台手动配置的成员关联")
                    .tag(tag))
            .POST("/plugins/PluginMembers/manual-links", this::save,
                builder -> builder.operationId("SaveManualLinks")
                    .description("保存后台手动配置的成员关联（覆盖式全量写入，需登录）")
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

    /** 保存：仅登录用户可用。未登录一律 403。 */
    private Mono<ServerResponse> save(ServerRequest request) {
        return request.principal()
            .filter(principal -> !"anonymousUser".equals(principal.getName()))
            .flatMap(principal -> request.bodyToMono(Payload.class)
                .flatMap(payload -> store.save(payload.links() == null ? List.of() : payload.links()))
                .flatMap(this::json))
            .switchIfEmpty(ServerResponse.status(org.springframework.http.HttpStatus.FORBIDDEN).build());
    }

    private Mono<ServerResponse> json(List<Link> links) {
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("links", links);
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body);
    }

    /** 请求体：{ links: [{ a, b, strength }, ...] } */
    public record Payload(List<Link> links) {
    }
}
