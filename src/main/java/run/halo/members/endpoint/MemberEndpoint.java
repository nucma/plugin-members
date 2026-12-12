package run.halo.members.endpoint;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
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
import run.halo.app.extension.GroupVersion;
import run.halo.members.cache.PendingApplicationStore;
import run.halo.members.exception.CaptchaRejectedException;
import run.halo.members.exception.RateLimitExceededException;
import run.halo.members.exception.DuplicateMemberException;
import run.halo.members.exception.PendingCapacityExceededException;
import run.halo.members.exception.ProblemResponses;
import run.halo.members.finders.MemberFinder;
import run.halo.members.security.RateLimitService;
import run.halo.members.security.SecurityService;
import run.halo.members.security.captcha.MemberCaptchaService;
import run.halo.members.service.ApplyVerificationMailer;
import run.halo.members.service.MailDeliveryGuard;
import run.halo.members.service.MemberService;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.utils.AvatarUtils;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.QqLinkUtils;
import run.halo.members.utils.QqUinResolver;
import run.halo.members.utils.RequestUtils;
import run.halo.members.validation.MemberSubmitRequestValidator;
import run.halo.members.validation.ValidSchool;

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
    private final MemberSubmitRequestValidator requestValidator;
    private final PendingApplicationStore pendingApplicationStore;
    private final ApplyVerificationMailer applyVerificationMailer;
    private final MailDeliveryGuard mailDeliveryGuard;

    /** 验证码有效期，与 {@link PendingApplicationStore} 和邮件里的「5 分钟」保持一致。 */
    static final long APPLY_CODE_EXPIRES_IN_SECONDS = Duration.ofMinutes(5).toSeconds();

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
            .POST("membersubmits/-/submit", this::submitMember,
                builder -> builder.operationId("SubmitMember")
                    .description("""
                        提交成员申请。开启邮箱验证时只做校验并发验证码，返回 applyToken；
                        客户端回填验证码后再调 /submit/verify 才真正入库。
                        """)
                    .tag(tag))
            .POST("membersubmits/-/submit/verify", this::verifyEmailCode,
                builder -> builder.operationId("VerifyMemberSubmitCode")
                    .description("校验申请邮箱验证码，通过后创建成员申请")
                    .tag(tag))
            .POST("membersubmits/-/submit/resend", this::resendEmailCode,
                builder -> builder.operationId("ResendMemberSubmitCode")
                    .description("重新发送申请邮箱验证码，令牌与已填内容保留")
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
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(captchaService.issue(request, null))
                .flatMap(result -> switch (result.status()) {
                    case ISSUED -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(new CaptchaResponse(result.identifier(),
                            "data:image/png;base64,"
                                + Base64.getEncoder().encodeToString(result.png()),
                            result.expiresInSeconds()));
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

    /**
     * 提交成员申请。
     *
     * <p>分两种走法：站点开了发信又勾了「申请需邮箱验证码」时，这里只做校验并发码，
     * 真正的入库留到 {@link #verifyEmailCode}；否则保持老行为一次建好。</p>
     */
    private Mono<ServerResponse> submitMember(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(performRateLimitCheck(request, config, "submit"))
                .then(request.bodyToMono(MemberSubmitRequest.class)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("提交内容不能为空")))
                    .flatMap(body -> requireValidCaptcha(config, body).thenReturn(body)))
                .flatMap(body -> config.requiresSubmitEmailVerify()
                    ? sendApplyVerificationCode(request, body)
                    : createMemberDirectly(body)))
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

    /** 未开启邮箱验证时的老路径：校验通过就直接建申请。 */
    private Mono<ServerResponse> createMemberDirectly(MemberSubmitRequest body) {
        return memberService.submitMember(body)
            .flatMap(member -> {
                log.info("成员申请提交成功: {}", member.getMetadata().getName());
                return ServerResponse.ok().bodyValue(member);
            });
    }

    /**
     * 校验字段、发邮箱验证码，把已校验的申请暂存起来等回填。
     *
     * <p>字段校验必须放在发信之前：学校名写错、QQ 号位数不对这些问题在第一步就要拦下来，
     * 否则用户得先收一封邮件、填完码再被告知内容不对，白白消耗一次发信额度。</p>
     */
    private Mono<ServerResponse> sendApplyVerificationCode(ServerRequest request,
        MemberSubmitRequest body) {
        return Mono.fromCallable(() -> requestValidator.validateAndSanitize(body))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(validated -> {
                String email = EmailUtils.resolveEmail(validated.email(), validated.qq());
                if (StringUtils.isBlank(email)) {
                    return problem(HttpStatus.BAD_REQUEST,
                        "https://halo.run/probs/invalid-member-application",
                        "成员申请内容无效", "请填写有效的 QQ 号，验证码要发到对应的 QQ 邮箱");
                }
                // 图形验证码挡的是「随手刷接口」，这里再按邮箱与 IP 各设一道：
                // 一张图一个 challenge，但换图是免费的，不按收件维度限流仍可对同一邮箱连发。
                if (!rateLimitService.isRequestAllowed("apply-code:" + email,
                    3, Duration.ofMinutes(10))) {
                    return problem(HttpStatus.TOO_MANY_REQUESTS,
                        "https://halo.run/probs/request-not-permitted",
                        "验证码发送过于频繁",
                        "这个邮箱 10 分钟内最多收 3 封申请验证码，请稍后再试");
                }
                if (!rateLimitService.isRequestAllowed(
                    "apply-code-ip:" + RequestUtils.getClientIP(request),
                    10, Duration.ofMinutes(10))) {
                    return problem(HttpStatus.TOO_MANY_REQUESTS,
                        "https://halo.run/probs/request-not-permitted",
                        "验证码发送过于频繁", "验证码请求过于频繁，请稍后再试");
                }
                return mailDeliveryGuard.unavailabilityReason()
                    .flatMap(reason -> reason.isPresent()
                        ? problem(HttpStatus.CONFLICT,
                            "https://halo.run/probs/member-application-unavailable",
                            "暂时无法发送验证码", reason.get())
                        : deliverApplyCode(validated, email));
            });
    }

    private Mono<ServerResponse> deliverApplyCode(MemberSubmitRequest validated, String email) {
        var issued = pendingApplicationStore.create(validated);
        return applyVerificationMailer
            .send(issued.token(), email, validated.displayName(), issued.code())
            .then(ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .bodyValue(new ApplyChallengeResponse(issued.token(), email,
                    APPLY_CODE_EXPIRES_IN_SECONDS)))
            .onErrorResume(error -> {
                // 信没交出去，这份暂存就永远等不到正确的码：立刻作废，让用户重来
                pendingApplicationStore.remove(issued.token());
                log.warn("成员申请验证码邮件提交失败: {}", error.toString());
                return problem(HttpStatus.BAD_GATEWAY,
                    "https://halo.run/probs/member-application-code-failed",
                    "验证码发送失败", "验证码邮件没能提交成功，请稍后重试或联系管理员");
            });
    }

    /**
     * 校验邮箱验证码并完成申请。
     */
    private Mono<ServerResponse> verifyEmailCode(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(performRateLimitCheck(request, config, "verify"))
                .then(request.bodyToMono(ApplyVerifyRequest.class)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("请填写验证码"))))
                .flatMap(body -> {
                    String token = StringUtils.trimToEmpty(body.applyToken());
                    String code = StringUtils.trimToEmpty(body.code());
                    if (token.isEmpty() || code.isEmpty()) {
                        return problem(HttpStatus.BAD_REQUEST,
                            "https://halo.run/probs/invalid-member-application-captcha",
                            "验证码无效", "请填写邮箱收到的 6 位验证码");
                    }
                    // 6 位数字只有一百万种组合，按 IP 收紧尝试次数；单份申请内部还有 5 次上限
                    if (!rateLimitService.isRequestAllowed(
                        "apply-verify-ip:" + RequestUtils.getClientIP(request),
                        20, Duration.ofMinutes(10))) {
                        return problem(HttpStatus.TOO_MANY_REQUESTS,
                            "https://halo.run/probs/request-not-permitted",
                            "请求过于频繁", "验证码尝试次数过多，请稍后重新获取");
                    }
                    return Mono.fromCallable(
                            () -> pendingApplicationStore.verifyAndConsume(token, code))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMap(verified -> verified
                            .<Mono<ServerResponse>>map(validated -> memberService
                                .submitMember(validated)
                                .flatMap(member -> {
                                    log.info("成员申请提交成功（邮箱已验证）: {}",
                                        member.getMetadata().getName());
                                    return ServerResponse.ok().bodyValue(member);
                                }))
                            .orElseGet(() -> problem(HttpStatus.BAD_REQUEST,
                                "https://halo.run/probs/invalid-member-application-captcha",
                                "验证码无效",
                                "验证码错误或已过期，请重新获取")));
                }))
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
            .doOnError(error -> log.error("成员申请验证码校验失败", error));
    }

    /**
     * 重发验证码：令牌和已填内容都保留，只换一张码。
     */
    private Mono<ServerResponse> resendEmailCode(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> performSecurityCheck(request, config)
                .then(request.bodyToMono(ApplyResendRequest.class)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("申请令牌不能为空"))))
                .flatMap(body -> {
                    String token = StringUtils.trimToEmpty(body.applyToken());
                    Optional<MemberSubmitRequest> pending = pendingApplicationStore.peek(token);
                    if (pending.isEmpty()) {
                        return problem(HttpStatus.BAD_REQUEST,
                            "https://halo.run/probs/invalid-member-application",
                            "申请已过期", "这次申请已超过 5 分钟，请重新填写申请表");
                    }
                    String email = EmailUtils.resolveEmail(pending.get().email(),
                        pending.get().qq());
                    if (StringUtils.isBlank(email)) {
                        return problem(HttpStatus.BAD_REQUEST,
                            "https://halo.run/probs/invalid-member-application",
                            "成员申请内容无效", "请返回重新填写有效的 QQ 号");
                    }
                    // 重发同样计入「同一邮箱 10 分钟 3 封」的额度，避免这里成为绕过限流的后门
                    if (!rateLimitService.isRequestAllowed("apply-code:" + email,
                        3, Duration.ofMinutes(10))) {
                        return problem(HttpStatus.TOO_MANY_REQUESTS,
                            "https://halo.run/probs/request-not-permitted",
                            "验证码发送过于频繁",
                            "这个邮箱 10 分钟内最多收 3 封申请验证码，请稍后再试");
                    }
                    Optional<String> code = pendingApplicationStore.reissueCode(token);
                    if (code.isEmpty()) {
                        return problem(HttpStatus.BAD_REQUEST,
                            "https://halo.run/probs/invalid-member-application",
                            "申请已过期", "这次申请已超过 5 分钟，请重新填写申请表");
                    }
                    return applyVerificationMailer
                        .send(token, email, pending.get().displayName(), code.get())
                        .then(ServerResponse.ok()
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(HttpHeaders.CACHE_CONTROL, "no-store")
                            .bodyValue(new ApplyChallengeResponse(token, email,
                                APPLY_CODE_EXPIRES_IN_SECONDS)))
                        .onErrorResume(error -> {
                            pendingApplicationStore.remove(token);
                            log.warn("成员申请验证码重发失败: {}", error.toString());
                            return problem(HttpStatus.BAD_GATEWAY,
                                "https://halo.run/probs/member-application-code-failed",
                                "验证码发送失败", "验证码邮件没能提交成功，请返回重新填写申请表");
                        });
                }));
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
                        log.warn("解析 QQ 好友链接失败：{} - {}", link, error.getMessage());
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
     * 校验并消费图形验证码；关闭验证码时直接放行，保证既有集成方式可继续使用。
     */
    private Mono<Void> requireValidCaptcha(SettingConfigMember.BasicConfig config,
        MemberSubmitRequest request) {
        return Mono.<Void>fromRunnable(() -> {
            if (!config.isEnableSubmitCaptcha()) {
                return;
            }
            if (!captchaService.verifyChallenge(request.challengeId(), request.captchaCode())) {
                log.warn("成员申请验证码校验失败");
                throw new CaptchaRejectedException("验证码错误或已过期，请重新获取");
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
        
        String captchaCode
    ) {}

    /**
     * 解析好友链接的入参
     */
    public record QqResolveRequest(String link) {}

    /**
     * 第一步（发码）的响应：客户端拿着令牌回填验证码。
     *
     * <p>{@code email} 回完整地址：这是用户自己刚填的 QQ 号推导出来的，掩码反而让人
     * 判断不了「到底发到哪个信箱了」，收不到信时无从核对。</p>
     */
    public record ApplyChallengeResponse(String applyToken, String email, long expiresInSeconds) {}

    /** 第二步：回填验证码。 */
    public record ApplyVerifyRequest(String applyToken, String code) {}

    /** 重发验证码：只需要令牌，内容在服务端暂存着。 */
    public record ApplyResendRequest(String applyToken) {}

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
    public record CaptchaResponse(String challengeId, String image, long expiresInSeconds) {}
}
