package run.halo.members.endpoint;

import static run.halo.members.MemberConstant.REVIEW_ACTION;
import static run.halo.members.MemberConstant.REVIEW_DESCRIPTION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.SUBMIT_REJECT_REASON;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_ACTION;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN_AT;
import static run.halo.members.MemberConstant.SUBMIT_REVIEWED_AT;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.Member;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.utils.ReviewTokenUtil;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

/**
 * 加入申请的「免登录审核」端点：管理员通知邮件里那两个按钮的落点。
 *
 * <p>与下架审核同一套安全约束：
 * <ul>
 *   <li>GET 只读渲染页面，绝不改状态——邮件客户端会预取链接；</li>
 *   <li>token 一次性，处理完立刻清注解；库里只存 SHA-256 摘要；</li>
 *   <li>链接本身即凭证，页面不依赖主题与登录态，样式全内联。</li>
 * </ul>
 * 审核结果用现有的 REVIEW_* 注解交给 MemberReconciler 统一发通知给申请人。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class MemberSubmitReviewEndpoint implements CustomEndpoint {

    static final Duration REVIEW_TOKEN_TTL = Duration.ofDays(14);
    static final int MAX_REASON_LENGTH = 500;

    /** 免登录审核端点独立限流（HALO-081）：统一按客户端 IP 限制 token 爆破频率。 */
    private static final run.halo.members.security.RateLimitService REVIEW_RATE_LIMIT =
        new run.halo.members.security.RateLimitService();
    private static final int REVIEW_RATE_LIMIT_MAX = 30;
    private static final Duration REVIEW_RATE_LIMIT_WINDOW = Duration.ofMinutes(5);

    private final ReactiveExtensionClient client;
    private final MemberFinderImpl memberFinder;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberSubmitReview";
        return route()
            .GET("/plugins/PluginMembers/submit/review", this::showReviewPage,
                builder -> builder.operationId("ShowSubmitReview")
                    .description("免登录的加入申请审核页，只读，不会改变成员状态")
                    .tag(tag))
            .POST("/plugins/PluginMembers/submit/review", this::submitReview,
                builder -> builder.operationId("SubmitSubmitReview")
                    .description("通过 / 驳回加入申请，token 一次性")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    /* ================= 页面 ================= */

    private Mono<ServerResponse> showReviewPage(ServerRequest request) {
        var limited = checkRateLimit(request);
        if (limited != null) {
            return limited;
        }
        String token = request.queryParam("token").orElse("");
        String action = request.queryParam("action").orElse("");
        return verifyToken(token)
            .flatMap(member -> html(200, reviewPage(member, token, action, null)))
            .onErrorResume(TokenException.class, error -> html(200, noticePage(
                "链接已失效", error.getMessage(),
                "如果这条申请仍需要处理，请登录后台在成员列表里审核。")))
            .onErrorResume(error -> {
                log.error("加载加入申请审核页失败", error);
                return html(500, noticePage("页面加载失败", "服务器出了点问题，请稍后重试。", ""));
            });
    }

    private Mono<ServerResponse> checkRateLimit(ServerRequest request) {
        String ip = run.halo.members.utils.RequestUtils.getClientIP(request);
        if (!REVIEW_RATE_LIMIT.isRequestAllowed("submit-review:" + ip,
            REVIEW_RATE_LIMIT_MAX, REVIEW_RATE_LIMIT_WINDOW)) {
            log.warn("免登录审核请求过于频繁，拒绝 ip={}", ip);
            return html(429, noticePage("请求过于频繁",
                "尝试次数过多，请稍后再试，或在 Halo 后台审核该申请。", ""));
        }
        return null;
    }

    private Mono<ServerResponse> submitReview(ServerRequest request) {
        var limited = checkRateLimit(request);
        if (limited != null) {
            return limited;
        }
        return request.formData()
            .flatMap(form -> {
                String token = StringUtils.defaultString(form.getFirst("token"));
                String action = StringUtils.defaultString(form.getFirst("action"));
                String reason = StringUtils.defaultString(form.getFirst("reason")).trim();
                if (reason.length() > MAX_REASON_LENGTH) {
                    return Mono.just(noticePage("驳回理由过长",
                        "驳回理由不能超过 " + MAX_REASON_LENGTH + " 字。", ""));
                }
                return verifyToken(token)
                    .flatMap(member -> "approve".equals(action)
                        ? approve(member)
                        : "reject".equals(action)
                            ? reject(member, reason, token)
                            : Mono.just(noticePage("操作无效", "没有识别到通过或驳回动作。", "")));
            })
            .onErrorResume(TokenException.class, error -> Mono.just(noticePage(
                "链接已失效", error.getMessage(),
                "同一条申请只能处理一次。若状态仍不对，请登录后台手动调整。")))
            .flatMap(page -> html(200, page))
            .onErrorResume(error -> {
                log.error("提交加入申请审核失败", error);
                return html(500, noticePage("处理失败", "服务器出了点问题，请稍后重试。", ""));
            });
    }

    /* ================= 通过与驳回 ================= */

    private Mono<String> approve(Member member) {
        return Mono.fromCallable(() -> {
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            member.getSpec().setStatus("APPROVED");
            annotations.put(REVIEW_ACTION, "SUBMIT_REVIEW");
            annotations.put(SUBMIT_REVIEW_ACTION, "APPROVED");
            annotations.put(SUBMIT_REVIEWED_AT, Instant.now().toString());
            annotations.put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_PENDING);
            consumeToken(annotations);
            return member;
        })
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(client::update)
            .doOnNext(updated -> memberFinder.evictCache())
            .thenReturn(resultPage("已通过", "该成员申请已通过，结果通知已发给申请人。", true));
    }

    private Mono<String> reject(Member member, String rejectReason, String token) {
        if (rejectReason.isEmpty()) {
            return Mono.just(reviewPage(member, token, "reject", "驳回理由不能为空，请填写后再提交。"));
        }
        if (rejectReason.length() > MAX_REASON_LENGTH) {
            return Mono.just(reviewPage(member, token, "reject",
                "驳回理由过长（最多 " + MAX_REASON_LENGTH + " 字），请精简后再提交。"));
        }
        return Mono.fromCallable(() -> {
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            member.getSpec().setStatus("REJECTED");
            annotations.put(REVIEW_ACTION, "SUBMIT_REJECT");
            annotations.put(SUBMIT_REVIEW_ACTION, "REJECTED");
            annotations.put(SUBMIT_REVIEWED_AT, Instant.now().toString());
            annotations.put(REVIEW_DESCRIPTION, rejectReason);
            annotations.put(SUBMIT_REJECT_REASON, rejectReason);
            annotations.put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_PENDING);
            consumeToken(annotations);
            return member;
        })
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(client::update)
            .doOnNext(updated -> memberFinder.evictCache())
            .thenReturn(resultPage("已驳回", "该成员申请已驳回，理由已发给申请人。", false));
    }

    private static void consumeToken(Map<String, String> annotations) {
        annotations.remove(SUBMIT_REVIEW_TOKEN);
        annotations.remove(SUBMIT_REVIEW_TOKEN_AT);
    }

    /* ================= token ================= */

    private Mono<Member> verifyToken(String rawToken) {
        String token = StringUtils.defaultString(rawToken).trim();
        String memberName = ReviewTokenUtil.memberName(token);
        if (memberName.isEmpty()) {
            return Mono.error(new TokenException("审核链接不完整，请复制邮件里的完整链接。"));
        }
        return client.fetch(Member.class, memberName)
            .switchIfEmpty(Mono.error(new TokenException("找不到这条申请的成员记录。")))
            .flatMap(member -> {
                if (!"PENDING".equals(member.getSpec().getStatus())) {
                    return Mono.error(new TokenException("这条申请已经处理过了。"));
                }
                var annotations = MetadataUtil.nullSafeAnnotations(member);
                String stored = annotations.get(SUBMIT_REVIEW_TOKEN);
                if (StringUtils.isBlank(stored)) {
                    return Mono.error(new TokenException("这条申请已经处理过了。"));
                }
                if (!java.security.MessageDigest.isEqual(
                    stored.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    ReviewTokenUtil.sha256(token)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                    return Mono.error(new TokenException("审核链接与本条申请不匹配。"));
                }
                if (isExpired(annotations.get(SUBMIT_REVIEW_TOKEN_AT))) {
                    return Mono.error(new TokenException("审核链接已超过 14 天有效期。"));
                }
                return Mono.just(member);
            });
    }

    private boolean isExpired(String issuedAt) {
        // 缺少签发时间无法判断有效期，按已过期处理（fail-closed，HALO-081）
        if (StringUtils.isBlank(issuedAt)) {
            return true;
        }
        try {
            return Instant.parse(issuedAt).plus(REVIEW_TOKEN_TTL).isBefore(Instant.now());
        } catch (DateTimeParseException error) {
            // 过期时间畸形按已过期处理（fail-closed），否则脏值会让链接永不过期
            return true;
        }
    }

    /* ================= HTML ================= */

    private Mono<ServerResponse> html(int status, String body) {
        return ServerResponse.status(status)
            .contentType(MediaType.TEXT_HTML)
            .header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy",
                "default-src 'none'; style-src 'unsafe-inline'; img-src data:; "
                    + "form-action 'self'; base-uri 'none'")
            .bodyValue(body);
    }

    private String reviewPage(Member member, String token, String action, String error) {
        var spec = member.getSpec();
        String name = esc(StringUtils.defaultString(spec.getDisplayName()));
        String school = esc(StringUtils.defaultString(spec.getSchool()));
        String qq = esc(StringUtils.defaultString(spec.getQq()));
        boolean rejectOpen = "reject".equals(action) || error != null;
        String errorBlock = error == null ? "" :
            "<p style=\"margin:0 0 14px;padding:10px 12px;border-radius:6px;background:#fef2f2;color:#b91c1c;font-size:13px;\">" + esc(error) + "</p>";
        String rejectForm = "<form method=\"post\" action=\"\" style=\"margin-top:16px;padding-top:16px;border-top:1px solid #e5e7eb;" + (rejectOpen ? "" : "display:none;") + "\">"
            + "<input type=\"hidden\" name=\"token\" value=\"" + esc(token) + "\">"
            + "<input type=\"hidden\" name=\"action\" value=\"reject\">"
            + "<label for=\"reason\" style=\"display:block;font-size:13px;color:#475569;margin-bottom:6px;\">驳回理由（会发给申请人）</label>"
            + "<textarea id=\"reason\" name=\"reason\" rows=\"3\" placeholder=\"请说明驳回原因\" style=\"width:100%;box-sizing:border-box;padding:10px;border:1px solid #d7dce4;border-radius:6px;font:inherit;\"></textarea>"
            + "<button type=\"submit\" style=\"margin-top:10px;padding:10px 18px;border-radius:8px;background:#fff;color:#3f4756;border:1px solid #d7dce4;font-weight:600;cursor:pointer;\">确认驳回</button>"
            + "</form>";
        String content = ""
            + "<div style=\"font-size:13px;color:#64748b;\">成员申请审核</div>"
            + "<h2 style=\"margin:6px 0 18px;font-size:20px;color:#111827;\">" + name + "</h2>"
            + errorBlock
            + "<table role=\"presentation\" style=\"width:100%;border-collapse:collapse;font-size:14px;\">"
            + "<tr><td style=\"width:88px;padding:7px 0;color:#64748b;\">学校</td><td style=\"padding:7px 0;\">" + school + "</td></tr>"
            + "<tr><td style=\"padding:7px 0;color:#64748b;\">QQ 号</td><td style=\"padding:7px 0;\">" + qq + "</td></tr>"
            + "</table>"
            + "<form method=\"post\" action=\"\" style=\"margin-top:22px;\">"
            + "<input type=\"hidden\" name=\"token\" value=\"" + esc(token) + "\">"
            + "<input type=\"hidden\" name=\"action\" value=\"approve\">"
            + "<button type=\"submit\" style=\"padding:11px 22px;border-radius:8px;background:#c8323a;color:#fff;border:0;font-weight:600;font-size:14px;cursor:pointer;\">通过申请</button>"
            + "</form>"
            + rejectForm
            + "<p style=\"margin:18px 0 0;font-size:12px;color:#94a3b8;line-height:1.6;\">本链接免登录、只能使用一次；确认后结果通知会发给申请人。</p>";
        return shell("成员申请审核 · " + name, content);
    }

    private String resultPage(String title, String message, boolean approved) {
        String color = approved ? "#c8323a" : "#475569";
        return shell(title, "<div style=\"font-size:13px;color:" + color + ";font-weight:600;\">" + esc(title) + "</div>"
            + "<p style=\"margin:10px 0 0;font-size:14px;color:#475569;line-height:1.7;\">" + esc(message) + "</p>");
    }

    private String noticePage(String title, String message, String hint) {
        return shell(title, "<div style=\"font-size:13px;color:#b91c1c;font-weight:600;\">" + esc(title) + "</div>"
            + "<p style=\"margin:10px 0 0;font-size:14px;color:#475569;line-height:1.7;\">" + esc(message) + "</p>"
            + (hint.isEmpty() ? "" : "<p style=\"margin:8px 0 0;font-size:12px;color:#94a3b8;\">" + esc(hint) + "</p>"));
    }

    private String shell(String title, String content) {
        return """
            <!doctype html>
            <html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta name="robots" content="noindex,nofollow">
            <title>%s</title>
            <style>
              body{margin:0;background:#f5f6f8;color:#172033;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','Microsoft YaHei',sans-serif;line-height:1.7;}
              .card{max-width:520px;margin:48px auto;padding:26px 28px;background:#fff;border:1px solid #e5e7eb;border-radius:12px;box-shadow:0 8px 28px rgba(0,0,0,.06);}
              @media(max-width:560px){.card{margin:0;border:0;border-radius:0;box-shadow:none;}}
            </style>
            </head><body><main class="card">%s</main></body></html>
            """.formatted(esc(title), content);
    }

    private static String esc(String s) {
        return StringUtils.defaultString(s)
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static class TokenException extends RuntimeException {
        TokenException(String message) { super(message); }
    }
}
