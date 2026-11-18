package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.members.service.SettingConfigMember;

/**
 * 前台三条自助流程共用的验证策略配置。
 *
 * <p>匿名可读：表单必须在渲染前知道自己要不要显示邮箱验证码与发码图形验证码。
 * 老版主题仍可读 claim/verification-mode，本接口是新增的统一入口。</p>
 *
 * @since 0.0.50
 */
@Component
@RequiredArgsConstructor
public class VerificationConfigEndpoint implements CustomEndpoint {

    private final SettingConfigMember settingConfigMember;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberVerificationConfig";
        return route()
            .GET("/plugins/PluginMembers/verification-config", this::get,
                builder -> builder.operationId("GetMemberVerificationConfig")
                    .description("读取自助申请、认领、下架三条流程的邮箱验证码与发码图形验证码开关")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> get(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .map(config -> {
                var body = new LinkedHashMap<String, Object>();
                body.put("version", 1);
                body.put("emailEnabled", config.isSendEmail());
                body.put("apply", flow(config.isApplyEmailRequired(), config.isApplySendCaptcha()));
                body.put("claim", flow(config.isClaimEmailRequired(), config.isClaimSendCaptcha()));
                body.put("withdraw",
                    flow(config.isWithdrawEmailRequired(), config.isWithdrawSendCaptcha()));
                return body;
            })
            .flatMap(body -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body));
    }

    private Map<String, Object> flow(boolean emailRequired, boolean captchaRequired) {
        var map = new LinkedHashMap<String, Object>();
        map.put("emailRequired", emailRequired);
        map.put("captchaRequired", emailRequired && captchaRequired);
        return map;
    }
}
