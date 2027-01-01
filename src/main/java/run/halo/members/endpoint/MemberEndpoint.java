package run.halo.members.endpoint;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.GroupVersion;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.cache.VerificationCodeService;
import run.halo.members.exception.CaptchaRejectedException;
import run.halo.members.exception.RateLimitExceededException;
import run.halo.members.exception.DuplicateMemberException;
import run.halo.members.exception.PendingCapacityExceededException;
import run.halo.members.exception.ProblemResponses;
import run.halo.members.finders.MemberFinder;
import run.halo.members.security.RateLimitService;
import run.halo.members.security.SecurityService;
import run.halo.members.security.captcha.MemberCaptchaService;
import run.halo.members.service.MailDeliveryGuard;
import run.halo.members.service.MemberDirectMailService;
import run.halo.members.service.MemberService;
import run.halo.members.service.OfficialApplyBypass;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.utils.AvatarUtils;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.QqLinkUtils;
import run.halo.members.utils.QqUinResolver;
import run.halo.members.utils.RequestUtils;
import run.halo.members.validation.ValidSchool;

import static run.halo.members.MemberConstant.USER_MEMBER_APPLY_CODE;

/**
 * 成员管理匿名 API 端点（无需登录）
 * v2.0.0 - 集成安全检查和频率限制
 * 
 * @author Sky
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemberEndpoint implements CustomEndpoint {

    private final MemberFinder memberFinder;
    private final MemberService memberService;
    private final SettingConfigMember settingConfigMember;
    private final RateLimitService rateLimitService;
    private final SecurityService securityService;
    private final MemberCaptchaService captchaService;
    private final VerificationCodeService codeService;
    private final MailDeliveryGuard mailDeliveryGuard;
    private final NotificationCenter notificationCenter;
    private final MemberDirectMailService memberDirectMailService;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final ExternalLinkProcessor externalLinkProcessor;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.member.plugin.halo.run/v1alpha1/Member";
        return route()
            .GET("membergroups", this::listGroups,
                builder -> builder.operationId("ListMemberGroups")
                    .description("List all member groups")
                    .tag(tag))
            .POST("membersubmits/-/captcha", this::issueCaptcha,
                builder -> builder.operationId("IssueMemberCaptcha")
                    .description("创建一次性的成员申请图形验证码，客户端无需 Cookie")
                    .tag(tag))
            .POST("membersubmits/-/send-apply-code", this::sendApplyCode,
                builder -> builder.operationId("SendMemberApplyCode")
                    .description("图片验证通过后，向填写的 QQ 邮箱发送成员加入申请验证码")
                    .tag(tag))
            .POST("membersubmits/-/submit", this::submitMember,
                builder -> builder.operationId("SubmitMember")
                    .description("Submit member application")
                    .tag(tag))
            .POST("membersubmits/-/resolve-qq", this::resolveQq,
                builder -> builder.operationId("ResolveMemberQq")
                    .description("""
                        从 QQ 加好友链接取回 QQ 号，供申请表「传二维码 / 贴链接自动识别」使用。
                        只接受 qm.qq.com 的官方链接。
                        """)
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.member.plugin.halo.run/v1alpha1");
    }

    /**
     * 获取所有分组（过滤掉禁止申请的分组）
     * 注意：此接口为公开读取接口，不需要安全检查
     */
    private Mono<ServerResponse> listGroups(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                String[] forbiddenGroups = config.getForbidSelectedGroupName();
                List<String> forbiddenList = forbiddenGroups != null ? 
                    Arrays.asList(forbiddenGroups) : List.of();
                
                return memberFinder.listAllGroups()
                    .filter(group -> !forbiddenList.contains(group.getMetadata().getName()))
                    .collectList()
                    .flatMap(groups -> ServerResponse.ok().bodyValue(groups));
            })
            .doOnError(error -> log.error("获取分组列表失败", error));
    }

    /**
     * 创建图形验证码：challengeId 与图片一次性有效，提交时随表单回传，接口不依赖 Cookie。
     */
    private Mono<ServerResponse> issueCaptcha(ServerRequest request) {
        // 图形码绑定用途：认领/撤回流程与申请流程校验时按各自用途比对，签发必须按调用方声明的用途，
        // 否则认领/撤回拿到的码签发在 apply 用途下，校验永远不匹配（开启图码后永远失败）。
        String requestedPurpose = request.queryParam("purpose")
            .map(String::trim).orElse("");
        final String purpose;
        final String warning;
        if (requestedPurpose.isEmpty()) {
            // 主题前端未传 purpose 时仅按 Referer 的路径段精确推断，绝不看 query 子串（HALO-254）；
            // 推断不出时明确 400，绝不静默按 apply 签发导致认领/撤回发码永远失败（HALO-150/192）。
            String inferred = inferPurposeFromReferer(request.headers().firstHeader("Referer"));
            if (inferred != null) {
                purpose = inferred;
                warning = "未显式传 purpose，已根据来源路径按 " + inferred + " 用途签发";
            } else {
                return problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-argument",
                    "参数错误", "缺少图形码用途参数 purpose，请显式传入 apply/claim/withdraw");
            }
        } else if (MemberCaptchaService.PURPOSE_APPLY.equals(requestedPurpose)
            || MemberCaptchaService.PURPOSE_CLAIM.equals(requestedPurpose)
            || MemberCaptchaService.PURPOSE_WITHDRAW.equals(requestedPurpose)
            || MemberCaptchaService.PURPOSE_QQ_RESOLVE.equals(requestedPurpose)) {
            purpose = requestedPurpose;
            warning = "";
        } else {
            // 未知 purpose 明确报错，不再静默按申请用途签发（HALO-192）
            return problem(HttpStatus.BAD_REQUEST,
                "https://halo.run/probs/invalid-argument",
                "参数错误", "不支持的验证码用途");
        }
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(captchaService.issue(request, null, purpose))
                .flatMap(result -> switch (result.status()) {
                    case ISSUED -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(new CaptchaResponse(result.identifier(),
                            "data:image/png;base64,"
                                + Base64.getEncoder().encodeToString(result.png()),
                            result.expiresInSeconds(),
                            "",
                            purpose,
                            warning));
                    case RATE_LIMITED -> problem(HttpStatus.TOO_MANY_REQUESTS,
                        "https://halo.run/probs/request-not-permitted",
                        "请求过于频繁",
                        "验证码获取过于频繁，请 " + result.retryAfterSeconds() + " 秒后重试");
                    case UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "https://halo.run/probs/member-application-unavailable",
                        "服务暂时不可用", "验证码服务暂时不可用，请稍后重试");
                }))
            .onErrorResume(SecurityException.class, error ->
                problem(HttpStatus.FORBIDDEN,
                    "https://halo.run/probs/member-application-forbidden",
                    "请求被拒绝", "请求被安全策略拒绝"))
            .doOnError(error -> log.error("获取成员申请验证码失败", error));
    }

    /** 只匹配 Referer 的真实路径末段（/claim、/withdraw），完全忽略 query（HALO-254）。 */
    static String inferPurposeFromReferer(String referer) {
        if (referer == null || referer.isBlank()) {
            return null;
        }
        String path;
        try {
            path = java.net.URI.create(referer.trim()).getPath();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        if (path == null) {
            return null;
        }
        String trimmed = path.toLowerCase(java.util.Locale.ROOT).replaceAll("/+$", "");
        if ("/claim".equals(trimmed) || trimmed.endsWith("/claim")) {
            return MemberCaptchaService.PURPOSE_CLAIM;
        }
        if ("/withdraw".equals(trimmed) || trimmed.endsWith("/withdraw")) {
            return MemberCaptchaService.PURPOSE_WITHDRAW;
        }
        return null;
    }

    /**
     * 申请加入的发码闸门：先过一次性的图形验证码，再往填写的 QQ 邮箱发 6 位邮箱验证码。
     *
     * <p>与下架流程同构：图形验证码只挡「发码」这一步（防止把发信接口当免费邮件发送器），
     * 真正的申请凭据是邮箱验证码。新成员申请时成员尚未入库，收件地址只能由填的 QQ 号
     * 推导为 {@code QQ号@qq.com}，不存在「登记邮箱」，故这里不查成员表。
     *
     * <p>顺序：安全/限流 → 图形验证码（校验即消费）→ 邮件通道可用性 → 发码。
     */
    private Mono<ServerResponse> sendApplyCode(ServerRequest request) {
        return request.bodyToMono(SendApplyCodeRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))
            .flatMap(body -> settingConfigMember.getBasicConfig()
                .flatMap(config -> {
                    String qq = body.qq() == null ? "" : body.qq().trim();
                    return performSecurityCheck(request, config)
                        // 先限流再验图/密码：防止把官方密码入口变成免费撞库接口
                        .then(performRateLimitCheck(request, config, "send-apply-code"))
                        .then(Mono.fromCallable(() -> {
                            if (!qq.matches("\\d{5,12}")) {
                                throw new IllegalArgumentException("QQ 号格式不正确");
                            }
                            String typed = body.captchaCode() == null ? "" : body.captchaCode().trim();
                            // 官方直通密码：命中则不发邮件、不消费图形码，改发一次性提交票据
                            if (OfficialApplyBypass.matchesPassword(config.getOfficialApplyCode(), typed,
                                RequestUtils.getClientIP(request))) {
                                return java.util.Optional.of(OfficialApplyBypass.issueTicket(qq));
                            }
                            if (config.isApplyEmailRequired() && config.isApplySendCaptcha()) {
                                String challengeId = body.captchaChallengeId() == null
                                    ? "" : body.captchaChallengeId().trim();
                                if (challengeId.isEmpty() || typed.isEmpty()) {
                                    throw new CaptchaRejectedException("请先完成图形验证码");
                                }
                                if (!captchaService.verifyChallenge(MemberCaptchaService.PURPOSE_APPLY, request,
                                    challengeId, typed)) {
                                    throw new CaptchaRejectedException("图形验证码错误或已过期，请点击图片换一张");
                                }
                            }
                            return java.util.Optional.<String>empty();
                        })
                            // PBKDF2 + 渐进延迟是 CPU/阻塞操作，必须离开事件循环线程（HALO-151/296）
                            .subscribeOn(Schedulers.boundedElastic()))
                        .flatMap(bypassTicket -> {
                            if (bypassTicket.isPresent()) {
                                return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(Map.of(
                                        "success", true,
                                        "officialBypass", true,
                                        "ticket", bypassTicket.get(),
                                        "message", "校验通过，直接提交"));
                            }
                            if (!config.isApplyEmailRequired()) {
                                return problem(HttpStatus.CONFLICT,
                                    "https://halo.run/probs/member-apply-code-disabled",
                                    "邮箱验证码已关闭", "当前站点不需要申请邮箱验证码");
                            }
                            return checkQQRateLimit(qq)
                                .then(mailDeliveryGuard.unavailabilityReason())
                                .flatMap(reason -> reason.isPresent()
                                    ? problem(HttpStatus.CONFLICT,
                                        "https://halo.run/probs/member-apply-code-unavailable",
                                        "申请暂不可用", reason.get())
                                    : deliverApplyCode(qq, body));
                        });
                }))
            .onErrorResume(CaptchaRejectedException.class, error ->
                problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-member-application-captcha",
                    "图形验证码无效", error.getMessage()))
            .onErrorResume(RateLimitExceededException.class, error ->
                problem(HttpStatus.TOO_MANY_REQUESTS,
                    "https://halo.run/probs/request-not-permitted",
                    "请求过于频繁", error.getMessage()))
            .onErrorResume(IllegalArgumentException.class, error ->
                problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-member-application",
                    "申请验证码请求无效", error.getMessage()))
            .onErrorResume(SecurityException.class, error ->
                problem(HttpStatus.FORBIDDEN,
                    "https://halo.run/probs/member-application-forbidden",
                    "请求被拒绝", "请求被安全策略拒绝"))
            .doOnError(error -> log.error("发送成员申请验证码失败", error));
    }

    /** 同一 QQ 号 10 分钟内最多 3 封，避免换 IP 继续刷同一个邮箱。 */
    private Mono<Void> checkQQRateLimit(String qq) {
        return Mono.<Void>fromRunnable(() -> {
            if (!rateLimitService.isRequestAllowed(
                    "apply-code-qq:" + qq, 3, Duration.ofMinutes(10))) {
                throw new RateLimitExceededException("验证码发送过于频繁，请稍后再试");
            }
        });
    }

    /** 生成邮箱验证码并通过通知中心投递到 QQ 邮箱；验证码绑定规范化后的申请字段哈希（HALO-082）。 */
    private Mono<ServerResponse> deliverApplyCode(String qq, SendApplyCodeRequest body) {
        String email = EmailUtils.normalize(EmailUtils.resolveEmail(null, qq));
        if (email.isEmpty()) {
            return problem(HttpStatus.BAD_REQUEST,
                "https://halo.run/probs/invalid-member-application",
                "申请验证码请求无效", "QQ 号格式不正确");
        }
        String fieldHash = normalizedFieldHash(
            body.displayName(), body.school(), body.groupName(), body.qqFriendLink());
        if (fieldHash.isEmpty()) {
            return problem(HttpStatus.BAD_REQUEST,
                "https://halo.run/probs/invalid-member-application",
                "申请验证码请求无效", "发码必须携带申请资料以绑定验证码");
        }
        String key = applyCodeKey(qq, fieldHash);
        String code = codeService.generateCodeIfAbsent(key);
        if (code == null) {
            return problem(HttpStatus.TOO_MANY_REQUESTS,
                "https://halo.run/probs/request-not-permitted",
                "请求过于频繁", "验证码已在 5 分钟内发送过，请查收邮件或稍后重试");
        }
        return publishApplyCode(qq, email, code)
            .doOnError(error -> codeService.invalidateIfMatches(key, code))
            .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                    "success", true,
                    "message", "验证码已发送至 " + EmailUtils.mask(email) + "，5 分钟内有效",
                    "mail", EmailUtils.mask(email))))
            .onErrorResume(error -> {
                log.error("成员申请验证码邮件提交失败, QQ: {}", run.halo.members.utils.EmailUtils.maskQq(qq), error);
                return problem(HttpStatus.BAD_GATEWAY,
                    "https://halo.run/probs/member-apply-code-send-failed",
                    "验证码发送失败", "验证码邮件提交失败，请稍后重试");
            });
    }

    private Mono<Void> publishApplyCode(String qq, String email, String code) {
        var subject = Reason.Subject.builder()
            .apiVersion("api.member.plugin.halo.run/v1alpha1")
            .kind("Member")
            .name("apply-" + qq)
            .title("成员加入申请")
            .url(externalLinkProcessor.processLink("/members"))
            .build();
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("email", email);
        attrs.put("displayName", EmailUtils.mask(email));
        attrs.put("code", code);
        return memberDirectMailService.send(USER_MEMBER_APPLY_CODE, attrs, email)
            .timeout(Duration.ofSeconds(22)); // > 内层 SMTP 的 20s（含投递前一次重试）
    }

    private static String applyCodeKey(String qq, String fieldHash) {
        // 与下架/认领验证码分命名空间；必须带字段哈希，禁止回落旧键（HALO-082/300）
        return "apply:" + qq + ":" + fieldHash;
    }

    /**
     * 规范化申请字段并生成短哈希：大小写/前后空白归一化后参与绑定，
     * 防止拿到验证码后改昵称/学校/分组/好友链接提交（HALO-082）。
     */
    static String normalizedFieldHash(String displayName, String school, String groupName,
        String qqFriendLink) {
        String[] fields = {
            normalizeField(displayName), normalizeField(school),
            normalizeField(groupName), normalizeField(qqFriendLink)
        };
        boolean any = false;
        var payload = new StringBuilder();
        for (String field : fields) {
            if (!field.isEmpty()) {
                any = true;
            }
            payload.append(field.length()).append(':').append(field).append('|');
        }
        if (!any) {
            return "";
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
                .substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String normalizeField(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }

    private static String escapeExpressionValue(String value) {
        return value.replace("'", "''");
    }

    /**
     * 提交成员申请
     */
    private Mono<ServerResponse> submitMember(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(performRateLimitCheck(request, config, "submit"))
                .then(request.bodyToMono(MemberSubmitRequest.class)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("提交内容不能为空")))
                    // 图形验证码是「发码闸门」：在 send-apply-code 端点已校验并一次性消费，
                    // 提交阶段不再二次校验（widget 提交只带邮箱码，二次校验会让所有申请被 400 拒绝）。
                    // 真正的提交凭据是发到 QQ 邮箱的 6 位邮箱码，仍由 requireValidApplyCode 校验；
                    // 唯一例外是官方直通一次性票据（由 send-apply-code 校验官方密码后签发）。
                    .flatMap(body -> {
                        String ticket = body.challengeId() == null ? "" : body.challengeId().trim();
                        if (OfficialApplyBypass.consumeTicket(ticket, body.qq())) {
                            return Mono.just(new PreparedSubmit(body, true));
                        }
                        return requireValidApplyCode(config, body)
                            .thenReturn(new PreparedSubmit(body, false));
                    })))
            .flatMap(prepared -> prepared.officialBypass()
                ? memberService.submitMember(prepared.request(), true)
                : memberService.submitMember(prepared.request()))
            .flatMap(member -> {
                log.info("成员申请提交成功: {}", member.getMetadata().getName());
                return ServerResponse.ok().bodyValue(member);
            })
            .onErrorResume(CaptchaRejectedException.class, error ->
                problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-member-application-captcha",
                    "成员申请验证码无效", error.getMessage()))
            .onErrorResume(DuplicateMemberException.class, error ->
                problem(HttpStatus.CONFLICT,
                    "https://halo.run/probs/duplicate-member-application",
                    "成员申请重复", error.getMessage()))
            .onErrorResume(PendingCapacityExceededException.class, error ->
                problem(HttpStatus.CONFLICT,
                    "https://halo.run/probs/member-application-capacity-reached",
                    "待审核申请已满", error.getMessage()))
            .onErrorResume(SecurityException.class, error ->
                problem(HttpStatus.FORBIDDEN,
                    "https://halo.run/probs/member-application-forbidden",
                    "请求被拒绝", "请求被安全策略拒绝"))
            .onErrorResume(RateLimitExceededException.class, error ->
                problem(HttpStatus.TOO_MANY_REQUESTS,
                    "https://halo.run/probs/request-not-permitted",
                    "请求过于频繁", error.getMessage()))
            .onErrorResume(IllegalArgumentException.class, error ->
                problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-member-application",
                    "成员申请内容无效", error.getMessage()))
            .doOnError(error -> log.error("成员申请提交失败", error));
    }

    /**
     * 从好友链接解析 QQ 号。
     *
     * <p>二维码/短链里只有加密 token，号码在 QQ 跳转页的 {@code var rawuin = ...} 里，
     * 只能服务端跟一次跳转取回来（{@code qm.qq.com} 没有 CORS 头，浏览器做不到）。
     * 解析不出来不是错误：申请表允许手填，所以统一 200 + {@code qq: null}，
     * 前端据此把提示换成「请手动填写 QQ 号」即可。</p>
     */
    private Mono<ServerResponse> resolveQq(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(performRateLimitCheck(request, config, "resolveqq"))
                .then(request.bodyToMono(QqResolveRequest.class)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))))
            .flatMap(body -> {
                String link = body.link() == null ? "" : body.link().trim();
                String invalid = QqLinkUtils.validate(link);
                if (invalid != null) {
                    return problem(HttpStatus.BAD_REQUEST,
                        "https://halo.run/probs/invalid-member-application",
                        "好友链接无效", invalid);
                }
                return Mono.fromCallable(() -> QqUinResolver.resolve(link))
                    .subscribeOn(Schedulers.boundedElastic())
                    // 链接过期、token 无效、上游超时……对用户来说都是同一件事：
                    // 没认出号码，请手填。不能抛 500 让人以为整个申请坏了。
                    .onErrorResume(error -> {
                        log.warn("解析 QQ 好友链接失败（链接已脱敏） - {}", error.getMessage());
                        return Mono.just(Optional.empty());
                    })
                    .flatMap(resolved -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(QqResolveResponse.of(resolved)));
            })
            .onErrorResume(SecurityException.class, error ->
                problem(HttpStatus.FORBIDDEN,
                    "https://halo.run/probs/member-application-forbidden",
                    "请求被拒绝", "请求被安全策略拒绝"))
            .onErrorResume(RateLimitExceededException.class, error ->
                problem(HttpStatus.TOO_MANY_REQUESTS,
                    "https://halo.run/probs/request-not-permitted",
                    "请求过于频繁", error.getMessage()))
            .onErrorResume(IllegalArgumentException.class, error ->
                problem(HttpStatus.BAD_REQUEST,
                    "https://halo.run/probs/invalid-member-application",
                    "成员申请内容无效", error.getMessage()))
            .doOnError(error -> log.warn("解析 QQ 好友链接失败：{}", error.getMessage()));
    }

    private Mono<ServerResponse> problem(HttpStatus status, String type, String title,
        String detail) {
        return ProblemResponses.write(ProblemResponses.typeOf(status, type, title, detail));
    }

    /**
     * 邮箱验证码校验（成员加入申请的必填凭据）。
     *
     * <p>图形验证码只挡发码，真正证明「这个邮箱可用」的是发到 QQ 邮箱的 6 位码。
     * 校验会消费验证码：正确即作废，失败累计到上限同样作废，用户需重新获取。
     */
    private Mono<Void> requireValidApplyCode(SettingConfigMember.BasicConfig config,
                                             MemberSubmitRequest request) {
        return Mono.<Void>fromRunnable(() -> {
            if (!config.isApplyEmailRequired()) {
                return;
            }
            String qq = request.qq() == null ? "" : request.qq().trim();
            String code = request.code() == null ? "" : request.code().trim();
            if (qq.isEmpty()) {
                throw new IllegalArgumentException("QQ 号不能为空");
            }
            if (code.isEmpty()) {
                throw new IllegalArgumentException("请填写邮箱验证码");
            }
            String fieldHash = normalizedFieldHash(
                request.displayName(), request.school(), request.groupName(),
                request.qqFriendLink());
            if (fieldHash.isEmpty()) {
                throw new IllegalArgumentException("申请资料不完整，请重新获取邮箱验证码");
            }
            String boundKey = applyCodeKey(qq, fieldHash);
            if (!codeService.peekCode(boundKey, code)
                || !codeService.verifyCode(boundKey, code)) {
                throw new IllegalArgumentException("申请资料与邮箱验证码不匹配，请重新获取");
            }
        });
    }
    
    /**
     * 执行安全检查
     */
    private Mono<Void> performSecurityCheck(ServerRequest request,
        SettingConfigMember.BasicConfig config) {
        return Mono.fromRunnable(() -> {
            String clientIP = RequestUtils.getClientIP(request);
            String userAgent = RequestUtils.getUserAgent(request);

            if (!securityService.isRequestAllowed(clientIP, userAgent, config)) {
                log.warn("安全检查失败 - IP: {}, User-Agent: {}", clientIP, userAgent);
                throw new SecurityException("请求被安全策略拒绝");
            }
        });
    }
    
    /**
     * 执行频率限制检查
     */
    private Mono<Void> performRateLimitCheck(ServerRequest request,
        SettingConfigMember.BasicConfig config, String scope) {
        return Mono.fromRunnable(() -> {
            if (!config.isEnableRateLimit()) {
                return;
            }

            String clientIP = scope + ":" + RequestUtils.getClientIP(request);
            int maxRequests = config.normalizedMaxRequestsPerMinute();
            
            if (!rateLimitService.isRequestAllowed(clientIP, maxRequests, Duration.ofMinutes(1))) {
                int remaining = rateLimitService.getRemainingRequests(clientIP, maxRequests);
                log.warn("频率限制触发 - IP: {}, 剩余请求数: {}", clientIP, remaining);
                throw new RateLimitExceededException("请求过于频繁，请稍后再试");
            }
        });
    }
    
    /**
     * 成员提交请求 - 增强验证
     */
    public record MemberSubmitRequest(
        @NotBlank(message = "账号名称不能为空")
        @Size(min = 2, max = 50, message = "账号名称长度必须在2-50字符之间")
        @Pattern(regexp = "^[\\u4e00-\\u9fa5a-zA-Z0-9\\s\\-_]+$", 
                 message = "账号名称包含非法字符")
        String displayName,
        
        // 邮箱可不传：申请表已隐藏该字段，缺省时服务端按 QQ 号推导为 `${qq}@qq.com`
        // （见 MemberSubmitRequestValidator），这里只对显式传入的值做格式约束。
        @Email(message = "邮箱格式不正确")
        String email,
        
        @NotBlank(message = "学校不能为空")
        @ValidSchool
        String school,
        
        @NotBlank(message = "QQ号不能为空")
        @Pattern(regexp = "^\\d{5,12}$", message = "QQ号格式不正确")
        String qq,
        
        String qqFriendLink,
        
        String groupName,
        
        String challengeId,
        
        String captchaCode,

        /** 发往 QQ 邮箱的 6 位邮箱验证码，验证身份的凭据（图形码只挡发码）。 */
        String code
    ) {}

    /** 提交请求加上是否官方直通（跳过邮箱码、强制 APPROVED）。 */
    private record PreparedSubmit(MemberSubmitRequest request, boolean officialBypass) {}

    /**
     * 解析好友链接的入参
     */
    public record QqResolveRequest(String link) {}
    /** 发码请求：QQ 号 + 一次性的图形验证码，图片码先过、通过后往 QQ 邮箱发邮箱码。 */
    public record SendApplyCodeRequest(
        String qq,
        String captchaChallengeId,
        String captchaCode,
        String displayName,
        String school,
        String groupName,
        String qqFriendLink
    ) {}

    /**
     * 解析结果：{@code qq} 为空表示这次没取到号码，前端提示手填即可。
     * {@code avatar} 与成员卡同一个模板（QQ 号 -> qlogo），前端只用来做预览。
     */
    public record QqResolveResponse(String qq, String avatar, String message) {

        static QqResolveResponse of(Optional<String> resolved) {
            return resolved
                .map(qq -> new QqResolveResponse(qq, AvatarUtils.defaultQqAvatar(qq), null))
                .orElseGet(() -> new QqResolveResponse(null, null, "没从这条链接里识别出 QQ 号"));
        }
    }

    /**
     * 图形验证码响应，图片以 data URL 返回，客户端只需回传 challengeId
     */
    public record CaptchaResponse(String challengeId, String image, long expiresInSeconds,
                                  String officialPrefix, String purpose, String warning) {}
}
