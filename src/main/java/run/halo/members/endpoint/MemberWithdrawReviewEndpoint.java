package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.Member;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.service.SettingConfigMember;

import static run.halo.members.MemberConstant.OFFLINE_AT;
import static run.halo.members.MemberConstant.OFFLINE_REASON;
import static run.halo.members.MemberConstant.OFFLINE_SOURCE;
import static run.halo.members.MemberConstant.WITHDRAW_EMAIL;
import static run.halo.members.MemberConstant.WITHDRAW_REASON;
import static run.halo.members.MemberConstant.WITHDRAW_REJECT_REASON;
import static run.halo.members.MemberConstant.WITHDRAW_REVIEW_ACTION;
import static run.halo.members.MemberConstant.WITHDRAW_REVIEWED_AT;
import static run.halo.members.MemberConstant.WITHDRAW_STATUS_BEFORE;
import static run.halo.members.MemberConstant.WITHDRAW_TOKEN;
import static run.halo.members.MemberConstant.WITHDRAW_TOKEN_AT;

/**
 * 下架申请的「一键审核」端点：邮件里那两个按钮的落点。
 *
 * <p>设计约束（都是踩过的坑）：
 * <ul>
 *   <li><b>GET 只渲染页面，绝不改状态</b> —— 邮件客户端与企业网关会预取正文里的链接，
 *       如果 GET 就通过，邮件还没被人看到成员就已经被下架了；</li>
 *   <li><b>token 一次性</b> —— 处理完立刻清掉注解，第二次点开只会看到「已处理」；</li>
 *   <li><b>库里存摘要</b> —— 注解可被读取，明文 token 等于把审核权限摊开；</li>
 *   <li><b>免登录</b> —— 链接本身就是凭证，为此页面不依赖主题、不依赖登录态，
 *       样式全部内联，手机邮箱里点开就能看清。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class MemberWithdrawReviewEndpoint implements CustomEndpoint {

    private static final Duration NOTIFY_TIMEOUT = Duration.ofSeconds(22); // 必须 > 内层 SMTP 的 20s（含投递前一次重试），否则发信没完成就被外层掐断
    /** 免登录审核端点独立限流（HALO-081）：限制 token 爆破频率。 */
    private static final run.halo.members.security.RateLimitService REVIEW_RATE_LIMIT =
        new run.halo.members.security.RateLimitService();
    private static final int REVIEW_RATE_LIMIT_MAX = 30;
    private static final Duration REVIEW_RATE_LIMIT_WINDOW = Duration.ofMinutes(5);

    private final ReactiveExtensionClient client;
    private final MemberFinderImpl memberFinder;
    private final MemberWithdrawEndpoint withdrawEndpoint;
    private final SettingConfigMember settingConfigMember;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberWithdrawReview";
        return route()
            .GET("/plugins/PluginMembers/withdraw/review", this::showReviewPage,
                builder -> builder.operationId("ShowWithdrawReview")
                    .description("免登录的下架审核页，只读，不会改变成员状态")
                    .tag(tag))
            .POST("/plugins/PluginMembers/withdraw/review", this::submitReview,
                builder -> builder.operationId("SubmitWithdrawReview")
                    .description("通过 / 驳回下架申请，token 一次性")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    /* ================= 页面 ================= */

    private Mono<ServerResponse> checkRateLimit(ServerRequest request) {
        String ip = run.halo.members.utils.RequestUtils.getClientIP(request);
        if (!REVIEW_RATE_LIMIT.isRequestAllowed("withdraw-review:" + ip,
            REVIEW_RATE_LIMIT_MAX, REVIEW_RATE_LIMIT_WINDOW)) {
            log.warn("免登录下架审核请求过于频繁，拒绝 ip={}", ip);
            return html(429, noticePage("请求过于频繁",
                "尝试次数过多，请稍后再试，或在 Halo 后台处理该下架申请。", ""));
        }
        return null;
    }

    private Mono<ServerResponse> showReviewPage(ServerRequest request) {
        var limited = checkRateLimit(request);
        if (limited != null) {
            return limited;
        }
        String token = request.queryParam("token").orElse("");
        // 邮件里「驳回申请」那个按钮带的是 action=reject：落到页面上就把驳回表单展开，
        // 省掉「点开了却不知道该点哪儿」的一步
        String action = request.queryParam("action").orElse("");
        return verifyToken(token)
            .flatMap(member -> html(200, reviewPage(member, token, action, null)))
            .onErrorResume(TokenException.class, error -> html(200, noticePage(
                "链接已失效", error.getMessage(),
                "如果这条申请仍需要处理，请登录后台在成员列表里手动下架。")))
            .onErrorResume(error -> {
                log.error("加载下架审核页失败", error);
                return html(500, noticePage("页面加载失败", "服务器出了点问题，请稍后重试。", ""));
            });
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
                log.error("提交下架审核失败", error);
                return html(500, noticePage("处理失败", "服务器出了点问题，请稍后重试。", ""));
            });
    }

    /* ================= 通过与驳回 ================= */

    private Mono<String> approve(Member member) {
        return Mono.fromCallable(() -> {
            Map<String, String> annotations = MetadataUtil.nullSafeAnnotations(member);
            String reason = StringUtils.defaultString(annotations.get(WITHDRAW_REASON));
            MemberWithdrawEndpoint.applyApproved(member, annotations, reason);
            return member;
        })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(target -> client.update(target))
            .doOnNext(updated -> memberFinder.evictCache())
            .flatMap(updated -> notifyReviewer(updated, "APPROVED")
                .thenReturn(resultPage(updated, true, "")));
    }

    private Mono<String> reject(Member member, String rejectReason, String token) {
        if (rejectReason.isEmpty()) {
            // 不跳「死胡同」提示页：直接把审核页带错误提示重新渲染一遍，驳回框保持展开，
            // token 也不消费 —— 管理员关掉邮件再点一次还是同一条申请
            return Mono.just(reviewPage(member, token, "reject", "驳回理由不能为空，请填写后再提交。"));
        }
        return Mono.fromCallable(() -> {
            var annotations = MetadataUtil.nullSafeAnnotations(member);
            String before = StringUtils.defaultIfBlank(annotations.get(WITHDRAW_STATUS_BEFORE), "APPROVED");
            member.getSpec().setStatus(before);
            annotations.put(WITHDRAW_REVIEW_ACTION, "REJECTED");
            annotations.put(WITHDRAW_REVIEWED_AT, Instant.now().toString());
            annotations.put(WITHDRAW_REJECT_REASON, rejectReason);
            // 一次性：无论通过还是驳回，处理完就把令牌作废
            annotations.remove(WITHDRAW_TOKEN);
            annotations.remove(WITHDRAW_TOKEN_AT);
            // 驳回不是下架，把这几个只有下架才该有的注解清掉，避免后台列表误显示为「已下线」
            annotations.remove(OFFLINE_AT);
            annotations.remove(OFFLINE_REASON);
            annotations.remove(OFFLINE_SOURCE);
            return member;
        })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(target -> client.update(target))
            .doOnNext(updated -> memberFinder.evictCache())
            .flatMap(updated -> notifyReviewer(updated, "REJECTED", rejectReason)
                .thenReturn(resultPage(updated, false, rejectReason)));
    }

    /**
     * 结果发回给申请人。
     *
     * <p>这里直接复用提交端点的发送实现：收件地址、reason 名称、正文里那几段文案
     * 都在一个地方维护，避免「申请邮件说 7 天、结果邮件说别的」这类前后不一致。
     */
    private Mono<Void> notifyReviewer(Member member, String result) {
        return notifyReviewer(member, result, "");
    }

    private Mono<Void> notifyReviewer(Member member, String result, String rejectReason) {
        return settingConfigMember.getBasicConfig()
            .timeout(NOTIFY_TIMEOUT)
            .onErrorResume(error -> {
                log.warn("下架审核通知：配置读取失败，跳过邮件", error);
                return Mono.empty();
            })
            .flatMap(config -> {
                var annotations = MetadataUtil.nullSafeAnnotations(member);
                String email = StringUtils.defaultIfBlank(
                    annotations.get(WITHDRAW_EMAIL),
                    StringUtils.defaultString(member.getSpec().getEmail()));
                String reason = StringUtils.defaultString(annotations.get(WITHDRAW_REASON));
                // 状态要翻成人话：直接把 APPROVED / REJECTED 塞进邮件，
                // 收件人看到的是一个他不可能认识的英文枚举
                String status = MemberWithdrawEndpoint.statusLabel(member.getSpec().getStatus());
                return withdrawEndpoint.publishWithdrawReviewNotice(member, email,
                    StringUtils.defaultString(member.getSpec().getDisplayName()),
                    StringUtils.defaultString(config.getAdminEmail()),
                    result, "APPROVED".equals(result) ? "已通过" : "未通过",
                    status, reason, config, rejectReason);
            });
    }

    /* ================= token ================= */


    private Mono<Member> verifyToken(String rawToken) {
        String token = StringUtils.defaultString(rawToken).trim();
        int dot = token.indexOf('.');
        if (dot <= 0) {
            return Mono.error(new TokenException("审核链接不完整，请复制邮件里的完整链接。"));
        }
        String memberName = token.substring(0, dot);
        return client.fetch(Member.class, memberName)
            .switchIfEmpty(Mono.error(new TokenException("找不到这条申请的成员记录。")))
            .flatMap(member -> {
                if (!"WITHDRAW_REQUESTED".equals(member.getSpec() == null
                    ? "" : member.getSpec().getStatus())) {
                    return Mono.error(new TokenException("这条申请已经处理过了。"));
                }
                var annotations = MetadataUtil.nullSafeAnnotations(member);
                String stored = annotations.get(WITHDRAW_TOKEN);
                if (StringUtils.isBlank(stored)) {
                    return Mono.error(new TokenException("这条申请已经处理过了。"));
                }
                if (!stored.equals(MemberWithdrawEndpoint.hashToken(token))) {
                    return Mono.error(new TokenException("审核链接与本条申请不匹配。"));
                }
                if (isExpired(annotations.get(WITHDRAW_TOKEN_AT))) {
                    return Mono.error(new TokenException("审核链接已超过 14 天有效期。"));
                }
                return Mono.just(member);
            });
    }

    private boolean isExpired(String issuedAt) {
        if (StringUtils.isBlank(issuedAt)) {
            return false;
        }
        try {
            var at = Instant.parse(issuedAt);
            return at.plus(MemberWithdrawEndpoint.REVIEW_TOKEN_TTL).isBefore(Instant.now());
        } catch (DateTimeParseException error) {
            // 时间戳坏掉时按「未过期」处理：宁可让管理员能处理，也不要因为一个脏值卡死流程
            return false;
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

    private String shell(String title, String content) {
        return """
            <!doctype html>
            <html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta name="robots" content="noindex,nofollow">
            <title>%s</title>
            <style>
              *{box-sizing:border-box}
              body{margin:0;padding:24px 14px 40px;background:#f4f5f7;color:#172033;
                font:15px/1.7 -apple-system,BlinkMacSystemFont,'Segoe UI','Microsoft YaHei',sans-serif;
                -webkit-text-size-adjust:100%%}
              .card{max-width:560px;margin:0 auto;background:#fff;border:1px solid #e5e7eb;
                border-radius:14px;overflow:hidden;box-shadow:0 10px 30px -18px rgba(15,23,42,.35)}
              .hd{padding:20px 22px 18px;border-bottom:1px solid #eef0f4;background:#fbfcfd}
              .kicker{font-size:12px;letter-spacing:.08em;color:#8b93a3;text-transform:uppercase}
              h1{margin:6px 0 0;font-size:20px;line-height:1.35}
              .tag{display:inline-block;margin-top:10px;padding:3px 10px;border-radius:999px;
                background:#fff4ed;color:#c2410c;font-size:12px;font-weight:600}
              .bd{padding:20px 22px 24px}
              dl{margin:0;display:grid;grid-template-columns:84px 1fr;gap:10px 12px;font-size:14px}
              dt{color:#7b8494}
              dd{margin:0;word-break:break-all}
              .reason{margin-top:18px;padding:12px 14px;border-radius:8px;background:#f7f8fa;
                border-left:4px solid #cbd2dd;font-size:14px;white-space:pre-wrap;word-break:break-word}
              .reason .lb{font-size:12px;color:#7b8494;margin-bottom:4px}
              .ops{display:flex;gap:10px;margin-top:22px;flex-wrap:wrap}
              .btn{flex:1 1 160px;display:inline-flex;align-items:center;justify-content:center;
                min-height:46px;padding:0 18px;border-radius:10px;border:1px solid transparent;
                font-size:15px;font-weight:600;text-decoration:none;cursor:pointer}
              .op-form{flex:1 1 160px;display:flex;margin:0}
              .op-form .btn{flex:1 1 auto}
              .btn-approve{background:#c8323a;color:#fff}
              .btn-reject{background:#fff;color:#3f4756;border-color:#d7dce4}
              .btn:active{transform:translateY(1px)}
              .hint{margin:16px 0 0;font-size:12.5px;color:#8b93a3;line-height:1.6}
              textarea{width:100%%;min-height:96px;margin-top:14px;padding:10px 12px;font:inherit;
                font-size:14px;border:1px solid #d7dce4;border-radius:10px;resize:vertical}
              .reject-box{margin-top:16px;padding-top:16px;border-top:1px dashed #e2e6ec;display:none}
              .reject-box.on{display:block}
              .reject-box .lb{font-size:13px;color:#7b8494}
              .err{margin-top:16px;padding:10px 12px;border-radius:8px;background:#fdeeee;
                color:#a3232a;border:1px solid #f0c9cc;font-size:13.5px}
              .result{text-align:center;padding:34px 22px 30px}
              .ico{width:54px;height:54px;margin:0 auto 14px;border-radius:50%%;display:grid;
                place-items:center;font-size:26px}
              .ico.ok{background:#eafaf1;color:#0f9d58}
              .ico.no{background:#fdeeee;color:#c8323a}
              h2{margin:0 0 8px;font-size:19px}
              p{margin:0}
              .muted{color:#7b8494;font-size:13.5px;margin-top:10px}
              @media (prefers-color-scheme:dark){
                body{background:#0f1216;color:#e6e9ef}
                .card{background:#171b21;border-color:#252b34;box-shadow:none}
                .hd{background:#1b2027;border-color:#252b34}
                dl dt,.muted,.reason .lb{color:#98a1b0}
                .reason{background:#1d232b;border-left-color:#39424f}
                .btn-reject{background:#1d232b;color:#dfe4ec;border-color:#2f3742}
                textarea{background:#131820;border-color:#2f3742;color:#e6e9ef}
                .reject-box{border-color:#2b333d}
                .reject-box .lb{color:#98a1b0}
                .err{background:#3a1c1e;color:#ff8f8f;border-color:#5a2a2d}
                .ico.ok{background:#123024;color:#3ddc84}
                .ico.no{background:#3a1c1e;color:#ff8f8f}
              }
            </style></head><body>%s</body></html>
            """.formatted(escapeHtml(title), content);
    }

    private String reviewPage(Member member, String token, String action, String error) {
        var spec = member.getSpec();
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        String reason = StringUtils.defaultString(annotations.get(WITHDRAW_REASON));
        String submittedAt = prettyTime(annotations.get(WITHDRAW_TOKEN_AT));
        String qq = StringUtils.defaultString(spec.getQq());
        String school = StringUtils.defaultString(spec.getSchool());
        // 申请前的状态：PENDING 的成员本来就没在公示，写「公示中」会误导审核人
        String statusLabel = "PENDING".equals(annotations.get(WITHDRAW_STATUS_BEFORE))
            ? "待审核（未公示）"
            : "公示中（未下架）";
        boolean rejectOpen = "reject".equals(action) || error != null;

        String content = """
            <div class="card">
              <div class="hd">
                <div class="kicker">NUCMA · 成员下架申请</div>
                <h1>%s</h1>
                <span class="tag">待处理</span>
              </div>
              <div class="bd">
                <dl>
                  <dt>学校</dt><dd>%s</dd>
                  <dt>QQ 号</dt><dd>%s</dd>
                  <dt>申请时间</dt><dd>%s</dd>
                  <dt>当前状态</dt><dd>%s</dd>
                </dl>
                <div class="reason"><div class="lb">下架理由</div>%s</div>

                <div class="ops">
                  <form method="post" class="op-form">
                    <input type="hidden" name="token" value="%s">
                    <input type="hidden" name="action" value="approve">
                    <button type="submit" class="btn btn-approve">通过并下架</button>
                  </form>
                  <button type="button" class="btn btn-reject" id="rejectToggle">驳回申请</button>
                </div>

                <form method="post" class="reject-box%s" id="rejectBox">
                  <input type="hidden" name="token" value="%s">
                  <input type="hidden" name="action" value="reject">
                  <div class="lb">驳回理由（会发给申请人）</div>
                  %s
                  <textarea name="reason" maxlength="200" required
                    placeholder="例如：未收到该账号本人的确认，请先在成员 QQ 上联系管理员"></textarea>
                  <div class="ops"><button type="submit" class="btn btn-reject">确认驳回</button></div>
                </form>

                <p class="hint">这段链接只能使用一次：点过通过或驳回之后立即失效，不会因转发而被人重复使用。</p>
              </div>
            </div>
            <script>
              (function(){
                var t=document.getElementById('rejectToggle');
                var box=document.getElementById('rejectBox');
                if(!t||!box)return;
                t.addEventListener('click',function(){
                  box.classList.toggle('on');
                  if(box.classList.contains('on')){
                    var ta=box.querySelector('textarea');
                    if(ta)ta.focus();
                  }
                });
              })();
            </script>
            """.formatted(
                escapeHtml(StringUtils.defaultIfBlank(spec.getDisplayName(), "未命名成员")),
                escapeHtml(escapeBlank(school)),
                escapeHtml(escapeBlank(qq)),
                escapeHtml(escapeBlank(submittedAt)),
                escapeHtml(statusLabel),
                escapeHtml(StringUtils.defaultIfBlank(reason, "（未填写）")),
                escapeHtml(token),
                rejectOpen ? " on" : "",
                escapeHtml(token),
                error == null ? "" : "<div class=\"err\">" + escapeHtml(error) + "</div>");
        return shell("下架申请审核", content);
    }

    private String resultPage(Member member, boolean approved, String rejectReason) {
        String name = StringUtils.defaultIfBlank(member.getSpec().getDisplayName(), "该成员");
        String content = """
            <div class="card">
              <div class="result">
                <div class="ico %s">%s</div>
                <h2>%s</h2>
                <p class="muted">%s</p>
                <p class="hint">这段链接已经失效，不能重复使用。处理结果会以邮件告知申请人。</p>
              </div>
            </div>
            """.formatted(
                approved ? "ok" : "no",
                approved ? "&#10003;" : "&#33;",
                approved ? "已通过，成员已下架" : "已驳回，成员保持原状",
                escapeHtml(approved
                    ? name + " 已从公示列表中移出。"
                    : name + " 的下架申请被驳回" + (rejectReason.isEmpty() ? "。" : "：" + rejectReason)));
        return shell("处理完成", content);
    }

    private String noticePage(String title, String message, String hint) {
        String content = """
            <div class="card">
              <div class="result">
                <div class="ico no">!</div>
                <h2>%s</h2>
                <p class="muted">%s</p>
                %s
              </div>
            </div>
            """.formatted(escapeHtml(title), escapeHtml(message),
            hint.isEmpty() ? "" : "<p class=\"hint\">" + escapeHtml(hint) + "</p>");
        return shell(title, content);
    }

    private String prettyTime(String iso) {
        if (StringUtils.isBlank(iso)) {
            return "";
        }
        try {
            var at = Instant.parse(iso);
            return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(java.time.ZoneId.of("Asia/Shanghai"))
                .format(at);
        } catch (DateTimeParseException error) {
            return iso;
        }
    }

    private String escapeBlank(String value) {
        return StringUtils.isBlank(value) ? "—" : value;
    }

    private String escapeHtml(String value) {
        return StringUtils.defaultString(value)
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;");
    }

    /** token 无效 / 已用 / 过期：统一当成「链接失效」页，不区分原因也不吐内部细节。 */
    private static class TokenException extends RuntimeException {
        TokenException(String message) {
            super(message);
        }
    }
}
