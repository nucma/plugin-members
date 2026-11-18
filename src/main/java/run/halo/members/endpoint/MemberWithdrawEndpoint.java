package run.halo.members.endpoint;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Duration;
import java.util.Base64;

import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.RequiredArgsConstructor;

import run.halo.app.core.extension.notification.Reason;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.Member;
import run.halo.members.cache.VerificationCodeService;
import run.halo.members.security.RateLimitService;
import run.halo.members.security.captcha.MemberCaptchaService;
import run.halo.members.service.MailDeliveryGuard;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.finders.impl.MemberFinderImpl;
import reactor.core.publisher.Mono;
import lombok.extern.slf4j.Slf4j;
import reactor.core.scheduler.Schedulers;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.RequestUtils;
import static run.halo.members.MemberConstant.*;

/**
 * 用户自助撤回申请端点
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
@RequestMapping("/plugins/PluginMembers/membersubmits")
public class MemberWithdrawEndpoint {

    /** 撤回原因上限：原因会写入成员注解并进入通知正文 */
    static final int MAX_REASON_LENGTH = 200;

    /**
     * 通知中心阻塞调用的超时上限。
     *
     * <p>通知中心是外部依赖，一旦卡住，无上限的 {@code block()} 会永久占住共享的
     * boundedElastic 线程，把整个撤回（乃至其它复用该线程池的接口）一起拖垮。
     * 这里统一给 10 秒：超时即放弃本次通知，不阻断主流程。
     */
    static final Duration NOTIFY_TIMEOUT = Duration.ofSeconds(10);

    /**
     * 下架审核链接的有效期。
     *
     * <p>需求承诺「7 个工作日内处理」，链接不能比处理窗口还短；同时它是一张免登录的
     * 通行证，留 14 天足够处理，过期即作废，避免旧邮件里的链接长期可点。
     */
    static final Duration REVIEW_TOKEN_TTL = Duration.ofDays(14);

    private static final SecureRandom TOKEN_RANDOM = new SecureRandom();

    private final ExtensionClient client;
    private final VerificationCodeService codeService;
    private final SettingConfigMember settingConfigMember;
    private final MailDeliveryGuard mailDeliveryGuard;
    private final MemberFinderImpl memberFinder;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final NotificationCenter notificationCenter;
    private final ExternalLinkProcessor externalLinkProcessor;
    private final RateLimitService rateLimitService;
    private final MemberCaptchaService captchaService;

    /**
     * 发送验证码。
     *
     * <p>入参从「邮箱 + QQ」改成「QQ + 图形验证码」：下架入口挂在成员卡片上，点哪张卡
     * 就带出哪个 QQ，用户不必再知道自己当初登记的是哪个邮箱；收件地址由服务端按
     * 「登记邮箱 → QQ 邮箱」的顺序解析（{@link EmailUtils#resolveEmail}）。
     *
     * <p>图形验证码必须在这里先过，并且是**一次性**的（verifyChallenge 会消费掉它）：
     * 这是挡住脚本往任意 QQ 邮箱灌验证码的唯一闸门 —— 放行一次就等于付一次邮件成本。
     */
    @PostMapping("/-/send-verification-code")
    public Mono<ResponseEntity<Object>> sendVerificationCode(
            @RequestBody WithdrawCodeRequest request,
            org.springframework.http.server.reactive.ServerHttpRequest httpRequest) {

        String memberName = StringUtils.trimToEmpty(request.member());
        String qq = StringUtils.trimToEmpty(request.qq());
        if (memberName.isEmpty() && qq.isEmpty()) {
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-request",
                "下架申请内容无效", "请提供成员信息"));
        }
        if (!qq.isEmpty() && !qq.matches("\\d{5,12}")) {
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-request",
                "下架申请内容无效", "QQ 号格式不正确"));
        }
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> {
                if (!config.isWithdrawEmailRequired()) {
                    return Mono.just(problem(HttpStatus.CONFLICT, "withdraw-code-disabled",
                        "邮箱验证码已关闭", "当前站点不需要下架邮箱验证码"));
                }
                // 限流放在验证码校验之前：一张图只能错几次，先卡住频次再验图，
                // 否则图形验证码本身会被拿去当「无限次撞库」的免费凭证
                if (!rateLimitService.isRequestAllowed("withdraw-code:" + identityOf(memberName, qq),
                    3, Duration.ofMinutes(10))) {
                    return Mono.just(problem(HttpStatus.TOO_MANY_REQUESTS, "request-not-permitted",
                        "请求过于频繁", "验证码发送过于频繁，请稍后再试"));
                }
                String clientIp = RequestUtils.getClientIP(httpRequest);
                if (!rateLimitService.isRequestAllowed("withdraw-code-ip:" + clientIp,
                    10, Duration.ofMinutes(10))) {
                    return Mono.just(problem(HttpStatus.TOO_MANY_REQUESTS, "request-not-permitted",
                        "请求过于频繁", "验证码发送过于频繁，请稍后再试"));
                }

                if (config.isWithdrawSendCaptcha()) {
                    String challengeId = StringUtils.trimToEmpty(request.captchaChallengeId());
                    String challengeCode = StringUtils.trimToEmpty(request.captchaCode());
                    if (challengeId.isEmpty() || challengeCode.isEmpty()) {
                        return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-captcha",
                            "请先填写图形验证码", "图形验证码未填写"));
                    }
                    if (!captchaService.verifyChallenge(challengeId, challengeCode)) {
                        return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-captcha",
                            "图形验证码错误", "图形验证码错误或已过期，请点击图片换一张"));
                    }
                }

                return mailDeliveryGuard.unavailabilityReason()
                    .flatMap(reason -> reason.isPresent()
                        ? Mono.just(problem(HttpStatus.CONFLICT, "withdraw-unavailable", "下架申请暂不可用",
                            reason.get()))
                        : sendVerificationCodeNow(memberName, qq));
            });
    }

    /**
     * 定位要申请下架的成员。
     *
     * <p>优先按成员资源名取（前台每位公示成员都有这个标识），取不到再退回 QQ 号匹配。
     * 这一步是「没有 QQ 号的成员也能申请下架」的关键：QQ 从主键降级成收件地址的来源，
     * 没有 QQ 但登记过邮箱的成员照样能收到验证码。
     */
    private Optional<Member> findTargetMember(String memberName, String qq) {
        if (StringUtils.isNotBlank(memberName)) {
            Optional<Member> byName = client.fetch(Member.class, memberName.trim())
                .filter(member -> member.getSpec() != null);
            if (byName.isPresent()) {
                return byName;
            }
        }
        if (StringUtils.isBlank(qq)) {
            return Optional.empty();
        }
        return findMemberForWithdraw(qq.trim());
    }

    /**
     * 验证码与限流的身份键。
     *
     * <p>成员资源名优先，它是唯一一定存在的标识；老前端只发 QQ 号时退回 QQ，
     * 两套前缀分开，避免同一个人的新旧请求互相覆盖验证码或吃掉限流额度。
     */
    private static String identityOf(String memberName, String qq) {
        return StringUtils.isNotBlank(memberName)
            ? "member:" + memberName.trim()
            : "qq:" + StringUtils.trimToEmpty(qq);
    }

    /**
     * 按 QQ 定位可申请下架的成员。
     *
     * <p>{@code spec.qq} 建了索引（见 MemberPlugin#start），直接下推查询；
     * 索引失败时退回全表，保证流程不被一次索引重建打断。
     */
    private Optional<Member> findMemberForWithdraw(String qq) {
        var options = run.halo.app.extension.ListOptions.builder()
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.qq", qq))
            .build();
        try {
            return matchWithdrawable(
                client.listAll(Member.class, options,
                    run.halo.app.extension.ExtensionUtil.defaultSort()), qq);
        } catch (RuntimeException error) {
            log.warn("成员索引查询失败，撤回回退全表扫描: {}", error.toString());
            return matchWithdrawable(
                client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                    run.halo.app.extension.ExtensionUtil.defaultSort()), qq);
        }
    }

    private Optional<Member> matchWithdrawable(List<Member> members, String qq) {
        return members.stream()
            .filter(member -> member.getSpec() != null)
            .filter(member -> qq.equals(StringUtils.trim(member.getSpec().getQq())))
            .findFirst();
    }

    private Mono<ResponseEntity<Object>> sendVerificationCodeNow(String memberName, String qq) {
        return Mono.fromCallable(() -> {
            Optional<Member> found = findTargetMember(memberName, qq);

            if (found.isEmpty()) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.NOT_FOUND,
                    "member-not-found", "未找到成员", "未找到对应的成员记录，请刷新页面后重试"));
            }

            Member member = found.get();
            String status = member.getSpec().getStatus();
            if (!"APPROVED".equals(status)
                && !"PENDING".equals(status)
                && !"WITHDRAW_REQUESTED".equals(status)) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.CONFLICT,
                    "withdraw-not-allowed", "成员状态不允许申请下架",
                    "该成员当前不在公示状态，无需申请下架"));
            }

            // 收件地址：成员登记的邮箱优先，没登记就用 QQ 号自带的 QQ 邮箱。
            // 请求里没带 QQ 时用成员自身登记的 QQ —— 前端只是不知道，成员档案里可能存着。
            String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
                StringUtils.defaultIfBlank(qq, member.getSpec().getQq()));
            if (StringUtils.isEmpty(email)) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.CONFLICT,
                    "withdraw-no-mailbox", "无法投递验证码",
                    "该成员没有登记联系邮箱，暂时无法通过邮件验证身份，请联系管理员处理"));
            }

            String key = verificationKey(identityOf(memberName, qq));
            // 已存在未失效的验证码时直接复用，不再重发：
            // 否则刷新界面就能反复触发发信，把验证码接口变成向任意邮箱投递的入口
            if (codeService.hasValidCode(key)) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.TOO_MANY_REQUESTS,
                    "verification-code-already-sent", "验证码已发送",
                    "验证码已在有效期内发送过，请查收邮件或稍后重试"));
            }
            String code = codeService.generateCode(key);
            Mono<Void> notice = publishVerificationCode(member, email, code)
                // 邮件没提交成功就保留验证码，会让用户在有效期内既收不到邮件也无法重新获取，
                // 所以通知失败时要作废刚生成的验证码并回 502
                .doOnError(error -> codeService.invalidate(key));
            return new NoticeOutcome(
                successResponse("验证码已发送至 " + EmailUtils.mask(email) + "，5 分钟内有效",
                    EmailUtils.mask(email)),
                notice,
                problem(HttpStatus.BAD_GATEWAY, "verification-code-send-failed",
                    "验证码发送失败", "验证码邮件提交失败，请稍后重试或联系管理员"),
                "提交下架验证码通知失败");
        }).subscribeOn(Schedulers.boundedElastic())
            .flatMap(this::completeWithNotice);
    }

    /**
     * 提交下架申请。
     *
     * <p>与旧「撤回」的三点差别：
     * <ul>
     *   <li><b>理由必填</b> —— 管理员要靠它判断；空理由的申请只能被驳回，等于让用户白跑一趟；</li>
     *   <li><b>提交后不自动下架</b> —— 状态置 WITHDRAW_REQUESTED，审核权交给邮件里的
     *       一次性链接（{@link MemberWithdrawReviewEndpoint}）；</li>
     *   <li><b>发三封</b> —— 成员 QQ 邮箱的受理回执、support 与 admin 的处理通知（带通过/驳回）；
     *       处理完再发结果通知。</li>
     * </ul>
     */
    @PostMapping("/-/withdraw")
    public Mono<ResponseEntity<Object>> withdraw(
            @RequestBody WithdrawRequest request) {

        String memberName = StringUtils.trimToEmpty(request.member);
        String qq = StringUtils.trimToEmpty(request.qq);
        if (memberName.isEmpty() && qq.isEmpty()) {
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-request",
                "下架申请内容无效", "请提供成员信息"));
        }

        String code = request.code == null ? "" : request.code.trim();
        String reason = request.reason == null ? "" : request.reason.trim();
        if (reason.isEmpty()) {
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "withdraw-reason-required",
                "请填写下架理由", "下架理由为必填项"));
        }
        // 理由会落到注解并出现在三封邮件正文里，先夹到 200 字以内，避免超长内容撑爆注解
        if (reason.length() > MAX_REASON_LENGTH) {
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "invalid-withdraw-request",
                "下架申请内容无效", "下架理由请控制在 " + MAX_REASON_LENGTH + " 字以内"));
        }
        String verificationKey = verificationKey(identityOf(memberName, qq));
        if (!rateLimitService.isRequestAllowed("withdraw-verify:" + verificationKey,
            10, Duration.ofMinutes(10))) {
            return Mono.just(problem(HttpStatus.TOO_MANY_REQUESTS, "request-not-permitted",
                "请求过于频繁", "验证码尝试次数过多，请稍后重新获取"));
        }
        return Mono.fromCallable(() -> {
            SettingConfigMember.BasicConfig config = readConfig();
            if (config == null || config.isWithdrawEmailRequired()) {
                if (StringUtils.isEmpty(code)) {
                    return NoticeOutcome.responseOnly(problem(HttpStatus.BAD_REQUEST,
                        "invalid-withdraw-request", "下架申请内容无效", "请提供邮箱验证码"));
                }
                boolean valid = codeService.verifyCode(verificationKey, code);
                if (!valid) {
                    return NoticeOutcome.responseOnly(problem(HttpStatus.BAD_REQUEST,
                        "invalid-verification-code", "验证码无效", "验证码错误，请重新输入"));
                }
            }

            Optional<Member> found = findTargetMember(memberName, qq);

            if (found.isEmpty()) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.NOT_FOUND,
                    "member-not-found", "未找到成员", "未找到对应的成员记录，请刷新页面后重试"));
            }

            Member member = found.get();
            String statusBefore = member.getSpec().getStatus();
            if (!"APPROVED".equals(statusBefore) && !"PENDING".equals(statusBefore)
                && !"WITHDRAW_REQUESTED".equals(statusBefore)) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.CONFLICT,
                    "withdraw-not-allowed", "成员状态不允许申请下架",
                    "该成员当前不在公示状态，无需申请下架"));
            }
            // 已有一条待处理的申请：不再建第二条（会覆盖掉上一张还在邮件里的审核链接）
            if ("WITHDRAW_REQUESTED".equals(statusBefore)) {
                return NoticeOutcome.responseOnly(problem(HttpStatus.CONFLICT,
                    "withdraw-already-requested", "已有一条待处理的下架申请",
                    "该成员的下架申请正在处理中，请留意邮件通知"));
            }

            String email = EmailUtils.resolveEmail(member.getSpec().getEmail(),
                StringUtils.defaultIfBlank(qq, member.getSpec().getQq()));
            String displayName = member.getSpec().getDisplayName();
            Map<String, String> annotations = MetadataUtil.nullSafeAnnotations(member);
            annotations.put(WITHDRAW_STATUS_BEFORE, statusBefore);
            annotations.put(WITHDRAW_EMAIL, email);
            annotations.put(WITHDRAW_REASON, reason);
            annotations.remove(WITHDRAW_REVIEW_ACTION);
            annotations.remove(WITHDRAW_REVIEWED_AT);

            // 自动通过：保留旧配置的能力，但走与人工通过完全相同的落地逻辑，
            // 避免出现两套「下架」写法（一套改状态、另一套忘了写 OFFLINE_* 注解）
            if (config != null && config.isAutoApproveWithdraw()) {
                applyApproved(member, annotations, reason);
                client.update(member);
                memberFinder.evictCache();
                Mono<Void> notice = config.isSendEmail()
                    ? publishWithdrawReviewNotice(member, email, displayName,
                        StringUtils.defaultString(config.getAdminEmail()),
                        "APPROVED", "已通过", "已下架", reason, config, "")
                    : null;
                return new NoticeOutcome(
                    successResponse("下架申请已自动通过，成员已下架"), notice, null,
                    "下架自动通过通知发送失败，成员已下架");
            }

            // 一次性审核链接：库里只存 SHA-256，注解被读到也拿不到能用的 token
            String token = newReviewToken(member.getMetadata().getName());
            annotations.put(WITHDRAW_TOKEN, hashToken(token));
            annotations.put(WITHDRAW_TOKEN_AT, Instant.now().toString());
            member.getSpec().setStatus("WITHDRAW_REQUESTED");
            client.update(member);
            memberFinder.evictCache();

            String reviewBase = externalLinkProcessor.processLink(
                "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/withdraw/review");
            String approveUrl = reviewBase + "?token=" + token + "&action=approve";
            String rejectUrl = reviewBase + "?token=" + token + "&action=reject";

            Mono<Void> notice = null;
            if (config != null && config.isSendEmail()) {
                notice = publishWithdrawReceipt(member, email, displayName, reason)
                    .then(publishWithdrawNotice(member, email, displayName, statusBefore,
                        reason, config, approveUrl, rejectUrl));
            }
            return new NoticeOutcome(
                successResponse("下架申请已提交，我们将在 7 个工作日内处理，请注意查收邮件"),
                notice, null, "下架申请通知发送失败，申请已提交");
        }).subscribeOn(Schedulers.boundedElastic())
            .flatMap(this::completeWithNotice);
    }

    /** 成员状态 → 中文展示名。英文枚举值不能出现在邮件正文里。 */
    static String statusLabel(String status) {
        return switch (StringUtils.defaultString(status)) {
            case "PENDING" -> "待审核";
            case "REJECTED" -> "已下架";
            case "WITHDRAW_REQUESTED" -> "下架申请处理中";
            default -> "公示中";
        };
    }

    /* ---------------- 审核 token ---------------- */

    /**
     * 一次性审核 token：{成员资源名}.{32 字节随机 base64url}。
     *
     * <p>前面带成员名是为了让审核页能 O(1) 取到记录 —— 纯随机串只能全表遍历比对摘要，
     * 成员上千后每次点邮件里的按钮都要扫一遍。
     */
    static String newReviewToken(String memberName) {
        byte[] bytes = new byte[32];
        TOKEN_RANDOM.nextBytes(bytes);
        return memberName + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 库里只存摘要：注解可被后台/其它插件读到，明文 token 等于把审核权限摊开。 */
    static String hashToken(String token) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(StringUtils.defaultString(token)
                .getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(out.length * 2);
            for (byte b : out) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    /**
     * 通过审核后的落地：成员置为已下架，并补齐后台「已下线」筛选依赖的注解。
     *
     * <p>与后台手动下架保持同一套注解（REVIEW_ACTION / OFFLINE_*），
     * 这样「从哪个入口下架的」在后台列表里能看出区别（source = WITHDRAW_REVIEW）。
     */
    static void applyApproved(Member member, Map<String, String> annotations, String reason) {
        String reviewedAt = Instant.now().toString();
        member.getSpec().setStatus("REJECTED");
        annotations.put(WITHDRAW_REVIEW_ACTION, "APPROVED");
        annotations.put(WITHDRAW_REVIEWED_AT, reviewedAt);
        annotations.put(REVIEW_ACTION, REVIEW_ACTION_WITHDRAW);
        annotations.put(REVIEW_DESCRIPTION, StringUtils.defaultIfBlank(reason, "成员申请下架"));
        annotations.put(OFFLINE_AT, reviewedAt);
        annotations.put(OFFLINE_REASON, StringUtils.defaultIfBlank(reason, "成员申请下架"));
        annotations.put(OFFLINE_SOURCE, "WITHDRAW_REVIEW");
        annotations.remove(WITHDRAW_TOKEN);
        annotations.remove(WITHDRAW_TOKEN_AT);
    }

    /** 配置读取：超时视为「未开启通知」，不让配置中心拖死申请流程。 */
    private SettingConfigMember.BasicConfig readConfig() {
        try {
            return settingConfigMember.getBasicConfig()
                .timeout(NOTIFY_TIMEOUT)
                .block();
        } catch (RuntimeException error) {
            log.warn("下架配置读取超时，按「无通知」处理", error);
            return null;
        }
    }

    /**
     * 业务准备结果与响应返回前要完成的通知链。
     *
     * @param response 最终响应
     * @param notice   响应返回前要完成的通知链，null 表示无通知
     * @param fallback 通知失败时改回的响应（如验证码场景回 502）；null 表示通知失败只记日志、
     *                 仍返回 {@code response}（撤回主流程语义：通知不吞结果）
     * @param failLog  通知失败时的日志文案
     */
    private record NoticeOutcome(ResponseEntity<Object> response, Mono<Void> notice,
                                 ResponseEntity<Object> fallback, String failLog) {
        static NoticeOutcome responseOnly(ResponseEntity<Object> response) {
            return new NoticeOutcome(response, null, null, null);
        }
    }

    /**
     * 等通知链完成后再返回响应。通知失败不改变主流程结果：
     * 有 fallback 时返回 fallback（并记 failLog），否则记 warn 后返回原响应。
     */
    private Mono<ResponseEntity<Object>> completeWithNotice(NoticeOutcome outcome) {
        Mono<Void> notice = outcome.notice();
        if (notice == null) {
            return Mono.just(outcome.response());
        }
        return notice.then(Mono.just(outcome.response()))
            .onErrorResume(error -> {
                if (outcome.fallback() != null) {
                    log.error(outcome.failLog(), error);
                    return Mono.just(outcome.fallback());
                }
                log.warn(outcome.failLog(), error);
                return Mono.just(outcome.response());
            });
    }

    private ResponseEntity<Object> problem(HttpStatus status, String typeSuffix, String title,
        String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("https://halo.run/probs/" + typeSuffix));
        problem.setTitle(title);
        return ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem);
    }

    private ResponseEntity<Object> successResponse(String message) {
        Map<String, Object> okMap = new HashMap<>();
        okMap.put("failed", false);
        okMap.put("message", message);
        return ResponseEntity.ok(okMap);
    }

    /**
     * 带收件地址的成功响应。
     *
     * <p>成员登记过邮箱时，验证码并不是发到「QQ号@qq.com」，前端无从得知真实地址，
     * 只能把脱敏后的地址回给前端展示 —— 用户要照着这个地址去翻邮箱。
     */
    private ResponseEntity<Object> successResponse(String message, String maskedMail) {
        Map<String, Object> okMap = new HashMap<>();
        okMap.put("failed", false);
        okMap.put("message", message);
        if (StringUtils.isNotBlank(maskedMail)) {
            okMap.put("mail", maskedMail);
        }
        return ResponseEntity.ok(okMap);
    }

    private Mono<Void> publishVerificationCode(Member member, String email, String code) {
        String url = externalLinkProcessor.processLink("/members");
        var subject = Reason.Subject.builder()
            .apiVersion(member.getApiVersion())
            .kind(member.getKind())
            .name(member.getMetadata().getName())
            .title(member.getSpec().getDisplayName())
            .url(url)
            .build();
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("email", email);
        attrs.put("displayName", member.getSpec().getDisplayName());
        attrs.put("code", code);
        var interestReason = new run.halo.app.core.extension.notification.Subscription.InterestReason();
        interestReason.setReasonType(USER_MEMBER_WITHDRAW_CODE);
        interestReason.setExpression("props.email == '%s'".formatted(escapeExpressionValue(email)));
        var subscriber = new run.halo.app.core.extension.notification.Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());
        // 先 subscribe 再 emit：通知中心按订阅关系投递，顺序反了邮件发不出去。
        // 整链一个超时，不再逐步 block 占住 boundedElastic 线程
        return notificationCenter.subscribe(subscriber, interestReason)
            .then(notificationReasonEmitter.emit(USER_MEMBER_WITHDRAW_CODE,
                builder -> builder.attributes(attrs)
                    .author(UserIdentity.anonymousWithEmail(email))
                    .subject(subject)
            ))
            .timeout(NOTIFY_TIMEOUT);
    }

    /**
     * 给 support + admin 的处理通知。
     *
     * <p>正文里带两个免登录的一次性链接（通过 / 驳回），管理员在手机邮件里就能处理，
     * 不必再登录后台翻成员列表 —— 这是这次下架流程能「7 个工作日内」跑完的关键。
     */
    private Mono<Void> publishWithdrawNotice(Member member, String email, String displayName,
        String statusBefore, String withdrawReason, SettingConfigMember.BasicConfig config,
        String approveUrl, String rejectUrl) {
        if (config == null) {
            return Mono.empty();
        }

        String adminUsername = StringUtils.defaultString(config.getAdminUsername());
        String adminEmail = StringUtils.defaultString(config.getAdminEmail());
        String supportEmail = StringUtils.defaultString(config.getSupportEmail());
        boolean notifyAdmin = config.isEnableAdminNotification()
            && StringUtils.isNotBlank(adminUsername);
        boolean emailAdmin = config.isSendEmail() && StringUtils.isNotBlank(adminEmail);
        boolean emailSupport = config.isSendEmail() && StringUtils.isNotBlank(supportEmail);
        if (!notifyAdmin && !emailAdmin && !emailSupport) {
            return Mono.empty();
        }
        var spec = member.getSpec();

        String url = externalLinkProcessor.processLink("/console/members");
        var reasonSubject = Reason.Subject.builder()
            .apiVersion(member.getApiVersion())
            .kind(member.getKind())
            .name(member.getMetadata().getName())
            .title(spec.getDisplayName())
            .url(url)
            .build();

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("adminUsername", adminUsername);
        attrs.put("adminEmail", adminEmail);
        attrs.put("supportEmail", supportEmail);
        attrs.put("withdrawEmail", email);
        attrs.put("displayName", displayName);
        attrs.put("qq", StringUtils.defaultString(spec.getQq()));
        attrs.put("school", spec.getSchool());
        attrs.put("statusBefore", statusLabel(statusBefore));
        attrs.put("withdrawReason", withdrawReason);
        attrs.put("reviewUrl", url);
        // 邮件模板里的「通过 / 驳回」按钮直接指这里；一次性，处理完即失效
        attrs.put("approveUrl", approveUrl);
        attrs.put("rejectUrl", rejectUrl);

        Mono<Void> chain = Mono.empty();
        if (notifyAdmin) {
            chain = chain.then(subscribeNotification(UserIdentity.of(adminUsername).name(),
                ADMIN_MEMBER_WITHDRAW, "adminUsername", adminUsername));
        }
        if (emailAdmin) {
            chain = chain.then(subscribeNotification(
                UserIdentity.anonymousWithEmail(adminEmail).name(),
                ADMIN_MEMBER_WITHDRAW, "adminEmail", adminEmail));
        }
        // support 与 admin 是两张独立订阅：模板按 props.adminEmail / props.supportEmail 匹配
        if (emailSupport) {
            chain = chain.then(subscribeNotification(
                UserIdentity.anonymousWithEmail(supportEmail).name(),
                ADMIN_MEMBER_WITHDRAW, "supportEmail", supportEmail));
        }

        return chain.then(notificationReasonEmitter.emit(ADMIN_MEMBER_WITHDRAW,
                builder -> builder.attributes(attrs)
                    .author(UserIdentity.anonymousWithEmail(email))
                    .subject(reasonSubject)
            ))
            .timeout(NOTIFY_TIMEOUT);
    }

    /**
     * 给申请人（该成员 QQ 邮箱）的受理回执。
     *
     * <p>提交后前台不下架、邮件也不一定立刻到，这封是「我们收到了」的唯一凭据，
     * 所以必须把申请理由和「7 个工作日」写进去。
     */
    private Mono<Void> publishWithdrawReceipt(Member member, String email, String displayName,
        String withdrawReason) {
        if (StringUtils.isEmpty(email)) {
            return Mono.empty();
        }
        String url = externalLinkProcessor.processLink("/members");
        var subject = Reason.Subject.builder()
            .apiVersion(member.getApiVersion())
            .kind(member.getKind())
            .name(member.getMetadata().getName())
            .title(displayName)
            .url(url)
            .build();

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("email", email);
        attrs.put("displayName", displayName);
        attrs.put("qq", StringUtils.defaultString(member.getSpec().getQq()));
        attrs.put("school", member.getSpec().getSchool());
        attrs.put("withdrawReason", withdrawReason);
        attrs.put("submittedAt", Instant.now().toString());
        attrs.put("reviewUrl", url);

        var interestReason = new run.halo.app.core.extension.notification.Subscription.InterestReason();
        interestReason.setReasonType(USER_MEMBER_WITHDRAW_RECEIPT);
        interestReason.setExpression("props.email == '%s'".formatted(escapeExpressionValue(email)));
        var subscriber = new run.halo.app.core.extension.notification.Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());
        return notificationCenter.subscribe(subscriber, interestReason)
            .then(notificationReasonEmitter.emit(USER_MEMBER_WITHDRAW_RECEIPT,
                builder -> builder.attributes(attrs)
                    .author(UserIdentity.anonymousWithEmail(email))
                    .subject(subject)
            ))
            .timeout(NOTIFY_TIMEOUT);
    }

    /** 包级共享：审核端点通过 / 驳回后也要发同一封结果邮件，文案只在这里维护一份。 */
    Mono<Void> publishWithdrawReviewNotice(Member member, String email, String displayName,
            String adminEmail, String reviewResult, String reviewStatus, String statusBefore,
            String withdrawReason, SettingConfigMember.BasicConfig config, String rejectReason) {
        if (config == null || !config.isSendEmail() || StringUtils.isEmpty(email)) {
            return Mono.empty();
        }

        String url = externalLinkProcessor.processLink("/members");
        var reasonSubject = Reason.Subject.builder()
            .apiVersion(member.getApiVersion())
            .kind(member.getKind())
            .name(member.getMetadata().getName())
            .title(displayName)
            .url(url)
            .build();
        
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("adminEmail", adminEmail);
        attrs.put("email", email);
        attrs.put("displayName", displayName);
        attrs.put("reviewResult", reviewResult);
        attrs.put("reviewStatus", reviewStatus);
        attrs.put("status", statusBefore);
        attrs.put("withdrawReason", withdrawReason);
        // 驳回理由单独给一个字段：模板里只有在「未通过」时才渲染它
        attrs.put("rejectReason", StringUtils.defaultString(rejectReason));
        attrs.put("reviewUrl", url);
        
        // 注册订阅：让 plugin-mail-template 能匹配到这个 reason
        var interestReason = new run.halo.app.core.extension.notification.Subscription.InterestReason();
        interestReason.setReasonType(USER_MEMBER_WITHDRAW_REVIEW);
        interestReason.setExpression("props.email == '%s'".formatted(escapeExpressionValue(email)));
        var subscriber = new run.halo.app.core.extension.notification.Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());
        return notificationCenter.subscribe(subscriber, interestReason)
            .then(notificationReasonEmitter.emit(USER_MEMBER_WITHDRAW_REVIEW,
                builder -> builder.attributes(attrs)
                    .author(UserIdentity.anonymousWithEmail(email))
                    .subject(reasonSubject)
            ))
            .timeout(NOTIFY_TIMEOUT);
    }

    private String escapeExpressionValue(String value) {
        return value.replace("'", "''");
    }

    private Mono<Void> subscribeNotification(String subscriberName, String reasonType,
        String propertyName, String value) {
        var interestReason = new run.halo.app.core.extension.notification.Subscription.InterestReason();
        interestReason.setReasonType(reasonType);
        interestReason.setExpression("props.%s == '%s'".formatted(propertyName,
            escapeExpressionValue(value)));
        var subscriber = new run.halo.app.core.extension.notification.Subscription.Subscriber();
        subscriber.setName(subscriberName);
        // 单步不做超时：整条通知链在调用方统一 timeout(NOTIFY_TIMEOUT)
        return notificationCenter.subscribe(subscriber, interestReason).then();
    }

    private String verificationKey(String identity) {
        // 与认领验证码分命名空间，避免跨流程复用与互相挡发信
        return "withdraw:" + identity;
    }

    /**
     * 发码请求：成员 + QQ + 图形验证码。图形验证码是发信的前置闸门。
     *
     * <p>{@code member} 是成员资源名（{@code metadata.name}），下架流程的主身份；
     * {@code qq} 只用于兜底定位与投递邮箱，没有 QQ 号的成员传空即可。
     */
    public record WithdrawCodeRequest(
        String member,
        String qq,
        String captchaChallengeId,
        String captchaCode
    ) {}

    /** 提交请求：成员 + QQ + 邮箱验证码 + 下架理由（必填）。 */
    public record WithdrawRequest(
        String member,
        String qq,
        String code,
        String reason
    ) {}
}
