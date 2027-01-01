package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.members.exception.ProblemResponses;
import run.halo.members.service.OfficialApplyBypass;
import run.halo.members.service.OfficialApplyBypassAuditStore;

/**
 * 官方直通密码后台管理接口（需成员管理权限，绝不出现在匿名分组，HALO-048）：
 * 生成带盐慢哈希供填入后台设置、查询已落库的爆破审计记录。
 */
@Component
@RequiredArgsConstructor
public class OfficialApplyBypassAdminEndpoint implements CustomEndpoint {

    private final OfficialApplyBypassAuditStore auditStore;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.member.plugin.halo.run/v1alpha1/OfficialApplyBypassAdmin";
        return route()
            .GET("members/-/official-bypass-audit", this::audit,
                builder -> builder.operationId("ListOfficialBypassAudit")
                    .description("查询官方直通密码爆破审计记录（需成员管理权限）")
                    .tag(tag))
            .POST("members/-/official-bypass-hash", this::hash,
                builder -> builder.operationId("HashOfficialBypassPassword")
                    .description("生成官方直通密码的带盐慢哈希摘要，供填入后台设置（需成员管理权限）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.member.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> audit(ServerRequest request) {
        return auditStore.loadEvents()
            .flatMap(events -> ServerResponse.ok()
                .bodyValue(Map.of("events", events == null ? List.of() : events)));
    }

    private Mono<ServerResponse> hash(ServerRequest request) {
        return request.bodyToMono(HashRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))
            .flatMap(body -> {
                try {
                    return ServerResponse.ok().bodyValue(Map.of(
                        "hash", OfficialApplyBypass.hashPassword(body.password())));
                } catch (IllegalArgumentException error) {
                    return ProblemResponses.problem(HttpStatus.BAD_REQUEST,
                        "invalid-official-bypass-password", "口令强度不足", error.getMessage());
                }
            });
    }

    public record HashRequest(String password) {}
}
