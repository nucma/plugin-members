package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.core.extension.notification.NotificationTemplate;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 成员邮件模板管理接口（仅后台、需成员管理权限）。
 *
 * <p>直接读写 Halo 的 NotificationTemplate 扩展；插件发信时每次都重新读取这些模板，
 * 因此在这里改完即时生效，不需要改插件代码或重启。</p>
 *
 * <p>放在 api.member.plugin.halo.run 分组下，由 roleTemplate.yaml 的
 * members/mail-templates 规则授权，匿名访问会被 Halo 拦下。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MailTemplateEndpoint implements CustomEndpoint {

    private static final String PREFIX = "template-";
    private static final List<String> TEMPLATE_NAMES = List.of(
        "admin-member-submit", "user-member-withdraw-code", "user-member-apply-code",
        "user-member-submit", "review-member-submit", "review-member-reject",
        "review-member-offline", "admin-member-withdraw", "user-member-withdraw-review",
        "user-member-withdraw-receipt", "user-member-claim-link", "user-member-claim-code"
    );

    private final ReactiveExtensionClient client;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "api.member.plugin.halo.run/v1alpha1/MailTemplate";
        return route()
            .GET("mail-templates", this::list,
                builder -> builder.operationId("ListMailTemplates")
                    .description("列出成员插件的 12 个邮件模板").tag(tag))
            .PUT("mail-templates/{name}", this::update,
                builder -> builder.operationId("UpdateMailTemplate")
                    .description("修改一个邮件模板的主题与正文").tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("api.member.plugin.halo.run", "v1alpha1");
    }

    private Mono<ServerResponse> list(ServerRequest request) {
        return client.listAll(NotificationTemplate.class, null, Sort.unsorted())
                .filter(t -> TEMPLATE_NAMES.contains(stripPrefix(t.getMetadata().getName())))
                .collectList()
                .flatMap(list -> {
                    var map = new java.util.LinkedHashMap<String, Object>();
                    for (var t : list) {
                        map.put(stripPrefix(t.getMetadata().getName()), toMap(t));
                    }
                    return ServerResponse.ok().bodyValue(map);
                });
    }

    private Mono<ServerResponse> update(ServerRequest request) {
        var name = request.pathVariable("name");
        if (!TEMPLATE_NAMES.contains(name)) {
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                .bodyValue(Map.of("message", "未知模板: " + name));
        }
        return request.bodyToMono(JsonNode.class)
            .flatMap(body -> client.fetch(NotificationTemplate.class, PREFIX + name)
                .flatMap(template -> {
                    var spec = template.getSpec();
                    if (spec == null) {
                        spec = new NotificationTemplate.Spec();
                        template.setSpec(spec);
                    }
                    var tpl = spec.getTemplate();
                    if (tpl == null) {
                        tpl = new NotificationTemplate.Template();
                        spec.setTemplate(tpl);
                    }
                    if (body.has("title")) tpl.setTitle(body.get("title").asText());
                    if (body.has("htmlBody")) tpl.setHtmlBody(body.get("htmlBody").asText());
                    if (body.has("rawBody")) tpl.setRawBody(body.get("rawBody").asText());
                    return client.update(template);
                })
                .flatMap(updated -> ServerResponse.ok().bodyValue(toMap(updated))))
            .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                .bodyValue(Map.of("message", "模板不存在: " + name)));
    }

    private static String stripPrefix(String name) {
        return name != null && name.startsWith(PREFIX) ? name.substring(PREFIX.length()) : name;
    }

    private static Map<String, Object> toMap(NotificationTemplate t) {
        var spec = t.getSpec();
        var tpl = spec == null ? null : spec.getTemplate();
        return Map.of(
            "name", stripPrefix(t.getMetadata().getName()),
            "title", tpl == null || tpl.getTitle() == null ? "" : tpl.getTitle(),
            "htmlBody", tpl == null || tpl.getHtmlBody() == null ? "" : tpl.getHtmlBody(),
            "rawBody", tpl == null || tpl.getRawBody() == null ? "" : tpl.getRawBody()
        );
    }
}
