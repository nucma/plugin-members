package run.halo.members.endpoint;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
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
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;
import run.halo.app.plugin.ApiVersion;
import run.halo.members.Member;
import run.halo.members.NotificationReasonPublisher;
import run.halo.members.cache.VerificationCodeService;
import run.halo.members.exception.ProblemResponses;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.security.RateLimitService;
import run.halo.members.security.SecurityService;
import run.halo.members.security.captcha.MemberCaptchaService;
import run.halo.members.service.ClaimTokenService;
import run.halo.members.service.MailDeliveryGuard;
import run.halo.members.service.MemberDirectMailService;
import run.halo.members.service.NotificationOutboxStore;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.utils.AvatarUtils;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.QqLinkUtils;
import run.halo.members.utils.RequestUtils;
import static run.halo.members.MemberConstant.USER_MEMBER_CLAIM_CODE;

/**
 * 成员 QQ 链接认领公开端点
 * 提供两种认领方式：
 * 1. 自助认领：成员输入 QQ 号 + qqFriendLink + 邮箱验证码
 * 2. Token 认领：成员点击管理员分发的认领链接
 *
 * @since 1.9.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class MemberClaimEndpoint implements CustomEndpoint {

    /** 全站每 10 分钟允许发出的认领验证码总数，防「换 IP 继续刷」的分布式枚举。 */
    private static final int GLOBAL_SEND_CODE_LIMIT = 200;

    /** 全站每 10 分钟允许的认领校验请求总数。 */
    private static final int GLOBAL_CLAIM_VERIFY_LIMIT = 500;

    /** 统一的验证码发送响应：命中与未命中返回同一句话，避免按 QQ 号探测成员是否存在。 */
    private static final String CLAIM_CODE_ACCEPTED_MESSAGE =
        "如该 QQ 号已在本站登记，验证码将发送至登记邮箱（或该号 QQ 邮箱），5 分钟内有效。"
            + "未收到请联系管理员核对登记邮箱。";

    private final ReactiveExtensionClient client;
    private final ClaimTokenService claimTokenService;
    private final VerificationCodeService codeService;
    private final RateLimitService rateLimitService;
    private final NotificationReasonPublisher notificationReasonPublisher;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final NotificationCenter notificationCenter;
    private final MemberDirectMailService memberDirectMailService;
    private final ExternalLinkProcessor externalLinkProcessor;
    private final MailDeliveryGuard mailDeliveryGuard;
    private final MemberCaptchaService captchaService;

    /** QQ 号格式：5-12 位数字（与申请发码口径一致）。 */
    private static final java.util.regex.Pattern QQ_PATTERN =
        java.util.regex.Pattern.compile("\\d{5,12}");
    private final SettingConfigMember settingConfigMember;
    private final SecurityService securityService;
    /**
     * 认领成功要清成员列表缓存。
     *
     * <p>前台成员卡是否显示「补全链接」只看 {@code spec.qqFriendLink} 有没有值，而列表缓存的
     * 失效指纹原本只比 status|groupName —— 补全链接这个动作两个都不改，于是缓存里的旧对象
     * （链接为空）会继续被拿去渲染，最长 5 分钟都显示成「未补全」，而后台读的是资源本体、
     * 立刻就有链接，两边对不上。这里写完就清，认领后刷新即生效。
     */
    private final MemberFinderImpl memberFinder;
    private final NotificationOutboxStore outboxStore;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.plugin.halo.run/v1alpha1/MemberClaim";
        return route()
            .POST("/plugins/PluginMembers/claim/send-code", this::sendClaimCode,
                builder -> builder.operationId("SendClaimCode")
                    .description("Send verification code to QQ email for self-service claim")
                    .tag(tag))
            .POST("/plugins/PluginMembers/claim", this::claimByQq,
                builder -> builder.operationId("ClaimByQq")
                    .description("Self-service claim: member enters QQ number and qqFriendLink")
                    .tag(tag))
            .GET("/plugins/PluginMembers/claim/verification-mode", this::getClaimVerificationMode,
                builder -> builder.operationId("GetClaimVerificationMode")
                    .description("Get verification mode used by self-service claim")
                    .tag(tag))
            .GET("/plugins/PluginMembers/claim/{token}", this::getClaimInfo,
                builder -> builder.operationId("GetClaimInfo")
                    .description("Get member info for token-based claim form")
                    .tag(tag))
            .POST("/plugins/PluginMembers/claim/{token}", this::claimByToken,
                builder -> builder.operationId("ClaimByToken")
                    .description("Submit qqFriendLink with claim token")
                    .tag(tag))
            .filter((request, next) -> next.handle(request).doOnNext(response -> {
                // 认领页与认领接口统一补安全头，防令牌经 Referer 外泄（HALO-081）
                response.headers().set("Referrer-Policy", "no-referrer");
                response.headers().set("X-Content-Type-Options", "nosniff");
                response.headers().set("Content-Security-Policy",
                    "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:; "
                        + "form-action 'self'; base-uri 'none'");
            }))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    private Mono<ServerResponse> sendClaimCode(ServerRequest request) {
        return request.bodyToMono(SendClaimCodeRequest.class)
            .flatMap(body -> {
                if (body.qq() == null || body.qq().isBlank()) {
                    return errorResponse(400, "QQ 号不能为空");
                }
                String qq = body.qq().trim();
                // QQ 格式不合法直接拒绝且不扣任何限流额度（HALO-062）
                if (!QQ_PATTERN.matcher(qq).matches()) {
                    return errorResponse(400, "QQ 号格式不正确");
                }
                String clientIP = RequestUtils.getClientIP(request);

                // 限流键不带 QQ 号：带上的效果是「换一个号换一个计数桶」，可以拿它逐号探测
                // 本站登记了哪些成员。改为按 IP 限速 + 一层全局兜底，防分布式换 IP 继续刷。
                if (!rateLimitService.isRequestAllowed(
                        clientIP + ":claim-send-code", 3, Duration.ofMinutes(10))
                    || !rateLimitService.isRequestAllowed(
                        "claim-send-code:global", GLOBAL_SEND_CODE_LIMIT, Duration.ofMinutes(10))) {
                    return errorResponse(429, "验证码发送过于频繁，请稍后再试");
                }

                return settingConfigMember.getBasicConfig()
                    .flatMap(config -> {
                        if (!config.isClaimEmailRequired()) {
                            return errorResponse(409, "当前站点不需要认领邮箱验证码");
                        }
                        // 图形验证码只挡「发码」这一步：认领凭据始终是邮箱验证码，
                        // 这里拦的是把发码接口当免费邮件发送器刷的行为。校验即消费。
                        String captchaError = config.isClaimSendCaptcha()
                            ? verifySendCaptcha(request, body) : null;
                        if (captchaError != null) {
                            return errorResponse(400, captchaError);
                        }
                        return mailDeliveryGuard.unavailabilityReason()
                            .flatMap(reason -> reason.isPresent()
                                ? errorResponse(409, reason.get())
                                : sendClaimCodeNow(qq));
                    });
            })
            .onErrorResume(error -> {
                log.error("发送认领验证码失败", error);
                return errorResponse(500, "发送验证码失败，请稍后重试");
            });
    }

    /**
     * 发码前的图形验证码校验。
     *
     * <p>本方法只服务于「限制发码频率」：验证码消费掉就作废，发信失败要重取一张。
     * 认领本身的身份验证是邮箱验证码，与这里无关。
     *
     * @return 通过返回 {@code null}；否则返回可直接回给前端的错误文案
     */
    private String verifySendCaptcha(ServerRequest request, SendClaimCodeRequest body) {
        String challengeId = body.captchaChallengeId() == null
            ? "" : body.captchaChallengeId().trim();
        String code = body.captchaCode() == null ? "" : body.captchaCode().trim();
        if (challengeId.isEmpty() || code.isEmpty()) {
            return "请输入图形验证码";
        }
        return captchaService.verifyChallenge(MemberCaptchaService.PURPOSE_CLAIM, request,
            challengeId, code)
            ? null : "图形验证码错误或已过期，请刷新后重试";
    }

    /**
     * 发送认领验证码。
     *
     * <p>分两段：前半段要查库、拼地址，是阻塞的，整体挪到 boundedElastic 上跑完就撤；
     * 后半段「订阅 + 发通知」是纯响应式 IO，直接在链上组合，不再在该线程里逐个 block。
     * 旧实现在同一个 Callable 里连 block 三次（查成员、subscribe、emit），等于一个请求
     * 霸占一个 worker 直到邮件发完。boundedElastic 是全 JVM 共享的默认 10×CPU 个线程，
     * 并发发码时会被互相等满，连带的通知都发不出去。
     */
    private Mono<ServerResponse> sendClaimCodeNow(String qq) {
        return Mono.fromCallable(() -> prepareClaimCode(qq))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(prepared -> {
                if (prepared.member() == null) {
                    return prepared.response();
                }
                return publishClaimCode(prepared.member(), prepared.email(),
                        prepared.code(), prepared.url())
                    .then(prepared.response())
                    .doOnSuccess(ignored ->
                        log.info("认领验证码已提交发送至 {}", EmailUtils.mask(prepared.email())))
                    .onErrorResume(error -> {
                        // 回滚验证码，否则用户会在整个有效期内被「已有验证码」挡住，却收不到邮件
                        codeService.invalidate(prepared.verificationKey());
                        log.error("提交认领验证码通知失败, QQ: {}", EmailUtils.maskQq(qq), error);
                        return errorResponse(502, "验证码发送失败，请稍后重试或联系管理员");
                    });
            });
    }

    /**
     * 发码前的同步准备：查成员、定收件地址、取退回地址、生成并登记验证码。
     *
     * <p>这里全是阻塞调用，只能跑在 boundedElastic 上，因此越短越好——不碰通知中心。
     */
    private PreparedClaimCode prepareClaimCode(String qq) {
        Member member = findMemberByQqSync(qq);
        if (member == null) {
            // 不能回 404：404 就是在告诉调用方「这个 QQ 号没登记」，可以逐号试出
            // 本站有哪些成员。命中与未命中统一返回同一句话，实际是否发信只留在日志里。
            log.info("认领验证码请求未匹配到成员, QQ: {}", EmailUtils.maskQq(qq));
            return PreparedClaimCode.rejected(claimCodeAccepted());
        }

        // 收件地址一律取该 QQ 号的 QQ 邮箱，见 claimVerificationEmail
        String resolvedEmail = claimVerificationEmail(member, qq);
        if (resolvedEmail == null || resolvedEmail.isEmpty()) {
            // 同上：邮箱不合规 / 未登记也不单独报错，否则又是一条存在性旁路
            log.info("认领验证码收件地址不可用, QQ: {}", EmailUtils.maskQq(qq));
            return PreparedClaimCode.rejected(claimCodeAccepted());
        }
        String verificationKey = verificationKey(resolvedEmail, qq);

        // 先取退回地址再占位发码：取地址失败时不会留下未发出的验证码占位
        String url = externalLinkProcessor.processLink("/members");
        String code = codeService.generateCodeIfAbsent(verificationKey);
        if (code == null) {
            // 本次并未真的发信，不能再报「已发送」；这条不泄露成员存在性，可以明说
            return PreparedClaimCode.rejected(
                errorResponse(429, "验证码已在 5 分钟内发送过，请稍后再试"));
        }
        return new PreparedClaimCode(member, resolvedEmail, code, verificationKey, url,
            claimCodeAccepted());
    }

    /**
     * 统一的「已受理」响应。
     *
     * <p>不再回显收件邮箱掩码，也不再区分「查无此号 / 邮箱不合规 / 已发送」——这三种情况
     * 返回同一个响应体，攻击方拿不到「该 QQ 号是否登记」的信号。
     */
    private Mono<ServerResponse> claimCodeAccepted() {
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "success", true,
                "message", CLAIM_CODE_ACCEPTED_MESSAGE
            ));
    }

    /**
     * 认领表单需要知道的两件事：验证方式（固定邮箱验证码）与「发码前要不要图形验证码」。
     *
     * <p>保留 {@code mode} 字段是为了让旧版主题（会读 mode / emailMode / avatarSource）
     * 在插件升级后不至于报错：它的判定都是「等于 custom/captcha 才开」，这里返回 email
     * 会让它落到「只发 QQ 邮箱、不显示上传按钮」的默认态，与新版行为一致。
     */
    private Mono<ServerResponse> getClaimVerificationMode(ServerRequest request) {
        return settingConfigMember.getBasicConfig()
            .flatMap(config -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                    "mode", config.effectiveClaimVerifyMode(),
                    // 邮箱与头像都不开放自定义，固定值让老前端也能落到同一分支
                    "emailMode", config.effectiveClaimEmailMode(),
                    "avatarSource", config.allowsCustomAvatar() ? "custom" : "qq",
                    "emailRequired", config.isClaimEmailRequired(),
                    "sendCaptcha", config.isClaimSendCaptcha()
                )));
    }

    private Mono<ServerResponse> claimByQq(ServerRequest request) {
        return request.bodyToMono(ClaimByQqRequest.class)
            .flatMap(body -> {
                if (body.qq() == null || body.qq().isBlank()) {
                    return errorResponse(400, "QQ 号不能为空");
                }
                if (body.qqFriendLink() == null || body.qqFriendLink().isBlank()) {
                    return errorResponse(400, "QQ 链接不能为空");
                }

                String qq = body.qq().trim();
                String friendLink = body.qqFriendLink().trim();
                String linkError = validateFriendLink(friendLink);
                if (linkError != null) {
                    return errorResponse(400, linkError);
                }
                // 格式校验前置：非法 QQ 不消耗限流额度/全局验证码额度（HALO-062）
                if (!QQ_PATTERN.matcher(qq).matches()) {
                    return errorResponse(400, "QQ 号格式不正确");
                }
                String clientIP = RequestUtils.getClientIP(request);

                // 同 sendClaimCode：限流键不带 QQ 号，否则换号即换计数桶
                if (!rateLimitService.isRequestAllowed(
                        clientIP + ":claim-verify", 10, Duration.ofMinutes(10))
                    || !rateLimitService.isRequestAllowed(
                        "claim-verify:global", GLOBAL_CLAIM_VERIFY_LIMIT, Duration.ofMinutes(10))) {
                    return errorResponse(429, "请求过于频繁，请稍后再试");
                }

                return settingConfigMember.getBasicConfig()
                    .flatMap(config -> {
                        boolean changesProfile = body.displayName() != null || body.school() != null;
                        boolean needEmailCode = config.isClaimEmailRequired() || changesProfile;
                        // HALO-217：重复 QQ 与未命中均在验码后返回同一模糊响应，禁止凭 QQ 枚举记录数
                        if (needEmailCode) {
                            String code = body.code() == null ? "" : body.code().trim();
                            String email = EmailUtils.normalize(EmailUtils.resolveEmail(null, qq));
                            if (code.isEmpty() || email.isEmpty()
                                || !codeService.peekCode(verificationKey(email, qq), code)) {
                                return errorResponse(400, "验证码错误或已过期");
                            }
                        }
                        return client.list(Member.class,
                                member -> qq.equals(member.getSpec().getQq()), null)
                            .collectList()
                            .flatMap(matches -> {
                                if (matches.size() != 1) {
                                    // 0 条与多条同响应，且与状态/占用冲突同文案，避免关闭邮箱码时枚举（HALO-217）
                                    return errorResponse(409, "该成员暂不可认领，请联系管理员");
                                }
                                return handleClaimByQq(matches.get(0), body, qq, friendLink, config);
                            });
                    });
            })
            .onErrorResume(error -> {
                log.error("自助认领失败", error);
                return errorResponse(500, "认领失败，请稍后重试");
            });
    }

    /**
     * QQ + 邮箱验证码认领的落库流程。
     *
     * <p>顺序（HALO-062/196）：先校验成员状态与占用关系，再消费邮箱验证码——
     * 状态/占用冲突返回 409 时验证码仍然有效，用户处理后无需重收验证码。
     */
    private Mono<ServerResponse> handleClaimByQq(Member member, ClaimByQqRequest body,
        String qq, String friendLink, SettingConfigMember.BasicConfig config) {
        var spec = member.getSpec();
        if (spec == null) {
            return errorResponse(409, "成员数据异常，请联系管理员");
        }
        boolean changesProfile = body.displayName() != null || body.school() != null;
        // 关闭邮箱验证码时，只允许补全 QQ 链接；改昵称/学校仍必须过邮箱验证码（HALO-084）
        boolean needEmailCode = config.isClaimEmailRequired() || changesProfile;
        // HALO-217：先校验邮箱验证码，再做状态/占用 409 判定，杜绝未授权凭 QQ 枚举成员状态。
        // 校验失败统一回模糊响应；命中与未命中均走同一文案。
        if (needEmailCode) {
            String verificationEmail = claimVerificationEmail(member, qq);
            if (verificationEmail.isEmpty()) {
                // 即使关闭 claimEmailRequired，改资料也必须能完成邮箱校验，不能任意码放行（HALO-084）
                return errorResponse(400, "验证码错误或已过期");
            }
            String code = body.code() == null ? "" : body.code().trim();
            // 先 peek 不消费：状态/占用 409 时保留验证码，避免用户重收（HALO-062/217）
            if (code.isEmpty()
                || !codeService.peekCode(verificationKey(verificationEmail, qq), code)) {
                return errorResponse(400, "验证码错误或已过期");
            }
        }
        var existingAnnotations = run.halo.app.extension.MetadataUtil.nullSafeAnnotations(member);
        if (!"APPROVED".equals(spec.getStatus())
            || (spec.getQqFriendLink() != null && !spec.getQqFriendLink().isBlank())
            || existingAnnotations.containsKey(CLAIM_PROFILE_PENDING_ANNOTATION)) {
            // 状态/占用/待审统一模糊文案，关闭邮箱码模式也无法凭响应区分（HALO-217）
            return errorResponse(409, "该成员暂不可认领，请联系管理员");
        }
        if (needEmailCode) {
            String code = body.code() == null ? "" : body.code().trim();
            String verificationEmail = claimVerificationEmail(member, qq);
            if (!codeService.verifyCode(verificationKey(verificationEmail, qq), code)) {
                return errorResponse(400, "验证码错误或已过期");
            }
        }
        // 已公示成员在 autoApprove=false 时任何拟改（含仅改链接/头像）都必须复核后才生效（HALO-196/247）；
        // 与现值完全一致时不建待审，避免无变更认领也 409 卡死（HALO-340）
        String avatar = AvatarUtils.defaultQqAvatar(spec.getQq());
        boolean deferProfile = !config.isAutoApproveClaim()
            && hasClaimChanges(member, body.displayName(), body.school(), friendLink, avatar);
        String pendingJsonValue = null;
        if (deferProfile) {
            String profileError = validateClaimProfile(body.displayName(), body.school(), friendLink);
            if (profileError != null) {
                return errorResponse(400, profileError);
            }
            pendingJsonValue = storePendingProfile(member, body.displayName(), body.school(),
                friendLink, avatar);
        } else {
            String profileError = applyProfile(member, body.displayName(), body.school());
            if (profileError != null) {
                return errorResponse(400, profileError);
            }
            spec.setQqFriendLink(friendLink);
        }
        final String pendingJson = pendingJsonValue;
        return client.update(member)
            .doOnNext(updated -> {
                memberFinder.evictCache();
                if (deferProfile) {
                    notifyAdminPendingProfile(updated, pendingJson, config);
                }
            })
            .flatMap(updated -> {
                // 待审时不发送「链接已生效」通知给成员本人，仅通知管理员复核（HALO-196）
                var notice = deferProfile
                    ? Mono.<Void>empty()
                    : notificationReasonPublisher.publishClaimLinkNotice(updated, buildClaimUrl(""))
                        .onErrorResume(error -> {
                            log.warn("认领成功通知发送失败, member: {}",
                                member.getMetadata().getName(), error);
                            return Mono.empty();
                        });
                return notice.then(Mono.defer(() -> ServerResponse.ok().bodyValue(Map.of(
                    "success", true,
                    "message", deferProfile
                        ? "认领资料已提交，需管理员复核后生效"
                        : "QQ 链接已更新"
                ))));
            });
    }

    private Mono<ServerResponse> getClaimInfo(ServerRequest request) {
        String token = request.pathVariable("token");
        return claimTokenService.validateToken(token)
            .flatMap(member -> {
                var spec = member.getSpec();
                return ServerResponse.ok().bodyValue(Map.of(
                    "name", member.getMetadata().getName(),
                    "displayName", spec.getDisplayName() != null ? spec.getDisplayName() : "",
                    "qq", spec.getQq() != null ? spec.getQq() : "",
                    "school", spec.getSchool() != null ? spec.getSchool() : "",
                    "avatar", spec.getAvatar() != null ? spec.getAvatar() : "",
                    "qqFriendLink", spec.getQqFriendLink() != null
                        ? spec.getQqFriendLink() : ""
                ));
            })
            // 令牌改为 SHA-256 摘要存储后，旧版明文认领链接必然失效；给出明确自助指引（HALO-152）
            .switchIfEmpty(errorResponse(404,
                "认领链接无效或已过期。若您使用的是升级前的旧链接，请联系管理员重新生成并发放认领链接"))
            .onErrorResume(error -> {
                log.error("获取认领信息失败", error);
                return errorResponse(500, "获取信息失败，请稍后重试");
            });
    }

    private Mono<ServerResponse> claimByToken(ServerRequest request) {
        String token = request.pathVariable("token");
        return request.bodyToMono(ClaimByTokenRequest.class)
            .flatMap(body -> {
                if (body.qqFriendLink() == null || body.qqFriendLink().isBlank()) {
                    return errorResponse(400, "QQ 链接不能为空");
                }
                String friendLink = body.qqFriendLink().trim();
                String linkError = validateFriendLink(friendLink);
                if (linkError != null) {
                    return errorResponse(400, linkError);
                }
                // token 路径原来既没有限流也没有「是否已被占用」检查：管理员把同一个认领链接
                // 群发出去时，谁先提交谁覆盖，后来者还能把已设置的链接再改一遍。
                String clientIP = RequestUtils.getClientIP(request);
                if (!rateLimitService.isRequestAllowed(
                        clientIP + ":claim-token", 10, Duration.ofMinutes(10))) {
                    return errorResponse(429, "请求过于频繁，请稍后再试");
                }
                return claimTokenService.validateToken(token)
                    .flatMap(member -> settingConfigMember.getBasicConfig()
                        .flatMap(config -> handleTokenClaim(member, body, friendLink, config)))
                    // 令牌改为 SHA-256 摘要存储后，旧版明文认领链接必然失效；给出明确自助指引（HALO-152）
            .switchIfEmpty(errorResponse(404,
                "认领链接无效或已过期。若您使用的是升级前的旧链接，请联系管理员重新生成并发放认领链接"));
            })
            .onErrorResume(error -> {
                log.error("Token 认领失败", error);
                return errorResponse(500, "认领失败，请稍后重试");
            });
    }

    /** 认领资料待审注解：autoApprove=false 时保存成员拟改的昵称/学校，供管理员复核（HALO-196）。 */
    public static final String CLAIM_PROFILE_PENDING_ANNOTATION =
        "member.plugin.halo.run/claim-profile-pending";

    /** 待审资料入库前统一按公示字段口径校验，防止超长 school / 非法链接写入注解（HALO-062）。 */
    private String validateClaimProfile(String displayName, String school, String qqFriendLink) {
        if (displayName != null) {
            String name = displayName.trim();
            if (name.isEmpty() || name.length() > 100
                || !securityService.isValidDisplayName(name, 100)) {
                return "账号名称不合法（2-100 个字符，仅中英文/日韩文/数字/空格及常见标点）";
            }
        }
        if (school != null) {
            String value = school.trim();
            if (!value.isEmpty() && !securityService.isValidSchoolName(value)) {
                return "学校名称不合法";
            }
        }
        if (qqFriendLink != null && !qqFriendLink.isBlank()) {
            String linkError = validateFriendLink(qqFriendLink.trim());
            if (linkError != null) {
                return linkError;
            }
        }
        return null;
    }

    /** 拟改值与现值完全一致时不建待审，避免无变更认领被 409 卡死（HALO-340）。 */
    private static boolean hasClaimChanges(Member member, String displayName, String school,
        String qqFriendLink, String avatar) {
        var spec = member.getSpec();
        if (spec == null) {
            return false;
        }
        if (displayName != null && !displayName.trim().equals(
            org.apache.commons.lang3.StringUtils.defaultString(spec.getDisplayName()))) {
            return true;
        }
        if (school != null && !school.trim().equals(
            org.apache.commons.lang3.StringUtils.defaultString(spec.getSchool()))) {
            return true;
        }
        if (qqFriendLink != null && !qqFriendLink.trim().equals(
            org.apache.commons.lang3.StringUtils.defaultString(spec.getQqFriendLink()))) {
            return true;
        }
        return avatar != null && !avatar.equals(
            org.apache.commons.lang3.StringUtils.defaultString(spec.getAvatar()));
    }

    /**
     * 把认领拟改的昵称/学校/头像/QQ 链接写入待审注解，随本次 update 一起落库；
     * 复核通过前不直接改 spec、也不进公开白名单（HALO-196/247）。
     */
    private String storePendingProfile(Member member, String displayName,
        String school, String qqFriendLink, String avatar) {
        try {
            var annotations = run.halo.app.extension.MetadataUtil.nullSafeAnnotations(member);
            var pending = new java.util.LinkedHashMap<String, String>();
            if (displayName != null) {
                pending.put("displayName", displayName);
            }
            if (school != null) {
                pending.put("school", school);
            }
            if (qqFriendLink != null) {
                pending.put("qqFriendLink", qqFriendLink);
            }
            if (avatar != null) {
                pending.put("avatar", avatar);
            }
            String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(pending);
            annotations.put(CLAIM_PROFILE_PENDING_ANNOTATION, json);
            log.info("[AUDIT][CLAIM-PROFILE-PENDING] member={} proposed={}",
                member.getMetadata().getName(), json);
            return json;
        } catch (Exception error) {
            log.warn("保存认领待审资料失败: {}", error.toString());
            return null;
        }
    }

    /**
     * 待审资料 update 落库成功后再通知管理员，失败入持久化 outbox；
     * 避免落库前异步发通知造成幻影通知（HALO-196/247）。
     */
    private void notifyAdminPendingProfile(Member updated, String pendingJson,
        run.halo.members.service.SettingConfigMember.BasicConfig config) {
        if (pendingJson == null || updated == null) {
            return;
        }
        String admin = config.getAdminUsername();
        if (org.apache.commons.lang3.StringUtils.isBlank(admin)) {
            return;
        }
        var attrs = new run.halo.app.notification.ReasonAttributes();
        attrs.put("adminUsername", admin);
        attrs.put("memberName", updated.getMetadata().getName());
        attrs.put("displayName", String.valueOf(updated.getSpec().getDisplayName()));
        attrs.put("pendingProfile", pendingJson);
        String title = "认领资料待复核：" + String.valueOf(updated.getSpec().getDisplayName());
        var subscriber = new run.halo.app.core.extension.notification.Subscription.Subscriber();
        subscriber.setName(run.halo.app.notification.UserIdentity.of(admin).name());
        var interest = new run.halo.app.core.extension.notification.Subscription.InterestReason();
        interest.setReasonType("admin-member-claim-profile");
        interest.setExpression("props.memberName == '"
            + updated.getMetadata().getName().replace("'", "''") + "'");
        var subject = run.halo.app.core.extension.notification.Reason.Subject.builder()
            .apiVersion(updated.getApiVersion())
            .kind(updated.getKind())
            .name(updated.getMetadata().getName())
            .title(title)
            .url("/console/members")
            .build();
        var reason = new run.halo.app.core.extension.notification.Reason();
        var reasonSpec = new run.halo.app.core.extension.notification.Reason.Spec();
        reasonSpec.setReasonType("admin-member-claim-profile");
        reasonSpec.setSubject(subject);
        reasonSpec.setAttributes(attrs);
        reason.setSpec(reasonSpec);
        // 先完成订阅再 notify，串行化避免订阅尚未生效导致管理员漏收通知（HALO-196/247）
        var attrsForOutbox = new HashMap<String, Object>(attrs);
        run.halo.members.AsyncTaskRegistry.track(
            notificationCenter.subscribe(subscriber, interest)
                .timeout(java.time.Duration.ofSeconds(5))
                .then(notificationCenter.notify(reason))
                .timeout(java.time.Duration.ofSeconds(10))
                .subscribe(ignored -> {}, error -> {
                    log.warn("认领资料待审管理员通知失败，已入 outbox: {}", error.toString());
                    outboxStore.enqueueInSiteNotice("admin-member-claim-profile", attrsForOutbox,
                        title, "/console/members");
                }));
    }

    /**
     * token 认领的落库部分：拆成独立方法，是为了在拿到配置之后再执行
     * （自动通过开关要先读到配置，才能决定落 PENDING 还是直接生效）。
     */
    private Mono<ServerResponse> handleTokenClaim(Member member, ClaimByTokenRequest body,
        String friendLink, SettingConfigMember.BasicConfig config) {
        var spec = member.getSpec();
        if (spec == null) {
            return errorResponse(409, "成员数据异常，请联系管理员");
        }
        if (spec.getQqFriendLink() != null && !spec.getQqFriendLink().isBlank()) {
            return errorResponse(409, "该成员的 QQ 链接已设置，无法重复认领");
        }
        if (!"APPROVED".equals(spec.getStatus())) {
            // 与邮箱路径一致：仅已公示成员可认领，且不把成员打回待审（HALO-062）
            return errorResponse(409, "该成员尚未公示，暂不能自助认领，请联系管理员");
        }
        boolean changesProfile = body.displayName() != null || body.school() != null;
        if (run.halo.app.extension.MetadataUtil.nullSafeAnnotations(member)
            .containsKey(CLAIM_PROFILE_PENDING_ANNOTATION)) {
            return errorResponse(409, "该成员资料待复核，请联系管理员");
        }
        // token 路径同样遵守审核开关（HALO-062）：未开自动通过时资料/链接/头像全部待审（HALO-196/247）；
        // 无实际变更时不建待审（HALO-340）
        String avatar = AvatarUtils.defaultQqAvatar(spec.getQq());
        boolean deferProfile = !config.isAutoApproveClaim()
            && hasClaimChanges(member, body.displayName(), body.school(), friendLink, avatar);
        String pendingJsonValue = null;
        if (deferProfile) {
            String profileError = validateClaimProfile(body.displayName(), body.school(), friendLink);
            if (profileError != null) {
                return errorResponse(400, profileError);
            }
            pendingJsonValue = storePendingProfile(member, body.displayName(), body.school(),
                friendLink, avatar);
        } else {
            String profileError = applyProfile(member, body.displayName(), body.school());
            if (profileError != null) {
                return errorResponse(400, profileError);
            }
            spec.setQqFriendLink(friendLink);
        }
        final String pendingJson = pendingJsonValue;
        return client.update(member)
            // 同上：链接一落库就让列表缓存失效，否则前台最长 5 分钟还显示「补全链接」
            .doOnNext(updated -> {
                memberFinder.evictCache();
                if (deferProfile) {
                    notifyAdminPendingProfile(updated, pendingJson, config);
                }
            })
            .flatMap(updated -> {
                Mono<Void> notice = deferProfile
                    ? Mono.empty()
                    : notificationReasonPublisher.publishClaimLinkNotice(updated, buildClaimUrl(""))
                        .onErrorResume(error -> Mono.empty());
                String message = deferProfile
                    ? "认领资料已提交，需管理员复核后生效，认领链接已失效"
                    : "QQ 链接已更新，认领链接已失效";
                return notice
                    .then(Mono.defer(() -> claimTokenService.invalidateToken(member.getMetadata().getName())))
                    .then(Mono.defer(() -> ServerResponse.ok().bodyValue(Map.of(
                        "success", true, "message", message))));
            });
    }

    /**
     * 写入认领时允许访客修改的资料：只有账号名称与学校，头像与邮箱都不开放。
     *
     * <p>头像固定回填该 QQ 号的官方头像——既补齐老成员缺失的头像，也覆盖历史上存过的
     * 自定义头像脏值；访客传什么都忽略。
     */
    private String applyProfile(Member member, String displayName, String school) {
        var spec = member.getSpec();
        if (displayName != null) {
            String name = displayName.trim();
            if (name.isEmpty()) {
                return "账号名称不能为空";
            }
            if (name.length() > 100) {
                return "账号名称不能超过100个字符";
            }
            // 与成员自助提交一致：昵称只接受中英文/数字/空格与 -_，挡住控制符与
            // 表情符号注入公示卡片。认领改名的长度上限 100（与上方检查一致）。
            if (!securityService.isValidDisplayName(name, 100)) {
                return "账号名称不合法（2-100 个字符，仅中英文/日韩文/数字/空格及常见标点）";
            }
            spec.setDisplayName(name);
        }
        if (school != null) {
            String value = school.trim();
            // 空字符串表示清空学校；非空时必须与成员自助提交口径一致（长度 + 字符集）。
            if (!value.isEmpty() && !securityService.isValidSchoolName(value)) {
                return "学校名称不合法";
            }
            spec.setSchool(value.isEmpty() ? null : value);
        }
        spec.setAvatar(AvatarUtils.defaultQqAvatar(spec.getQq()));
        return null;
    }

    private Mono<Member> findMemberByQq(String qq) {
        return client.list(Member.class,
            member -> qq.equals(member.getSpec().getQq()),
            null)
            .next();
    }

    private Member findMemberByQqSync(String qq) {
        var matches = client.list(Member.class,
                member -> qq.equals(member.getSpec().getQq()),
                null)
            .take(2)
            .collectList()
            // 必须带超时：请求跑在 boundedElastic 上，无界 block 会拖垮共享 worker 池（HALO-195）
            .timeout(java.time.Duration.ofSeconds(10))
            .block(java.time.Duration.ofSeconds(10));
        // 同一 QQ 存在多条成员记录时不能任取一条（HALO-062）：视为无效，需管理员清理
        if (matches == null || matches.size() != 1) {
            if (matches != null && matches.size() > 1) {
                log.warn("同一 QQ 存在多条成员记录，认领发码已拒绝: QQ={} count={}", EmailUtils.maskQq(qq), matches.size());
            }
            return null;
        }
        return matches.get(0);
    }

    /**
     * 与成员自助提交保持一致的 QQ 加好友链接规则，避免任意链接写入公示卡片与邮件
     */
    private String validateFriendLink(String qqFriendLink) {
        return QqLinkUtils.validate(qqFriendLink);
    }

    private String verificationKey(String email, String qq) {
        // 与撤回验证码分命名空间：否则一次撤回验证码会挡住认领发信，也能跨流程复用
        return "claim:" + email + ":" + qq;
    }

    /**
     * 认领验证码的收件地址：一律是该 QQ 号自带的 QQ 邮箱（QQ号@qq.com）。
     *
     * <p>这里不再接受任何请求方自填的邮箱。此前允许手填时，任何人只要知道成员公开的
     * QQ 号，就能把验证码发到自己信箱、通过校验，随后改写该成员的昵称、学校与 QQ 链接。
     * 收件地址只能由服务端从 QQ 号推导，才不存在这个旁路。
     *
     * <p>QQ 号异常拼不出邮箱时回退到成员登记邮箱，否则这批老成员会永久无法完成认领。
     */
    static String claimVerificationEmail(Member member, String qq) {
        String qqMail = EmailUtils.normalize(EmailUtils.resolveEmail(null, qq));
        if (!qqMail.isEmpty()) {
            return qqMail;
        }
        return EmailUtils.normalize(member.getSpec().getEmail());
    }

    /**
     * 订阅并投递验证码通知。
     *
     * <p>必须先 subscribe 再 emit：通知中心按订阅关系投递，顺序反了这条邮件就发不出去。
     * 两步用 {@code then} 串起来，调用方只拿到一个 Mono，不再在本线程里逐段 block。
     */
    private Mono<Void> publishClaimCode(Member member, String email, String code, String url) {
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
        // 直发邮件；超时后由调用方回滚验证码并回错误
        return memberDirectMailService.send(USER_MEMBER_CLAIM_CODE, attrs, email)
            .timeout(MemberWithdrawEndpoint.NOTIFY_TIMEOUT);
    }

    /**
     * 发码前的同步准备结果。
     *
     * @param response 待回给调用方的响应：{@code member} 为 null 时就是最终响应（未命中 /
     *                 地址不可用 / 冷却期），否则是「发信成功后」要回的那个响应。
     *                 一律用 {@code Mono<ServerResponse>} 传递，避免在事件循环线程上 block。
     */
    private record PreparedClaimCode(Member member, String email, String code,
                                     String verificationKey, String url,
                                     Mono<ServerResponse> response) {
        static PreparedClaimCode rejected(Mono<ServerResponse> response) {
            return new PreparedClaimCode(null, null, null, null, null, response);
        }
    }

    private String escapeExpressionValue(String value) {
        return value.replace("'", "''");
    }

    private String buildClaimUrl(String token) {
        return externalLinkProcessor.processLink("/claim?token=" + token);
    }

    /**
     * 认领类错误的统一出口：状态码决定 problem type 与标题，message 作为 detail。
     *
     * <p>曾经这里回的是 {@code {success:false, message:…}}，与成员提交接口的
     * problem+json 不是一套形态。现在按状态归类，前端只读 {@code detail} 即可。
     */
    private Mono<ServerResponse> errorResponse(int status, String message) {
        HttpStatus httpStatus = HttpStatus.resolve(status);
        if (httpStatus == null) {
            httpStatus = HttpStatus.BAD_REQUEST;
        }
        return ProblemResponses.problem(httpStatus, claimProblemSlug(httpStatus),
            claimProblemTitle(httpStatus), message);
    }

    private static String claimProblemSlug(HttpStatus status) {
        return switch (status) {
            case BAD_REQUEST -> "invalid-claim-request";
            case UNAUTHORIZED, FORBIDDEN -> "claim-forbidden";
            case NOT_FOUND -> "claim-target-not-found";
            case CONFLICT -> "claim-conflict";
            case TOO_MANY_REQUESTS -> "request-not-permitted";
            case BAD_GATEWAY -> "claim-notification-unavailable";
            case SERVICE_UNAVAILABLE -> "claim-service-unavailable";
            default -> "claim-request-failed";
        };
    }

    private static String claimProblemTitle(HttpStatus status) {
        return switch (status) {
            case BAD_REQUEST -> "认领请求内容无效";
            case UNAUTHORIZED, FORBIDDEN -> "认领请求被拒绝";
            case NOT_FOUND -> "认领目标不存在";
            case CONFLICT -> "认领冲突";
            case TOO_MANY_REQUESTS -> "请求过于频繁";
            case BAD_GATEWAY -> "通知服务不可用";
            case SERVICE_UNAVAILABLE -> "服务暂时不可用";
            default -> "认领处理失败";
        };
    }

    /**
     * 发码请求。{@code captchaChallengeId}/{@code captchaCode} 只在后台开启
     * 「发码前校验图形验证码」时必填——它限制的是发码频率，与认领凭据无关。
     */
    public record SendClaimCodeRequest(
        String qq,
        String captchaChallengeId,
        String captchaCode
    ) {}

    public record ClaimByQqRequest(
        String qq,
        String qqFriendLink,
        String code,
        String displayName,
        String school
    ) {}

    public record ClaimByTokenRequest(
        String qqFriendLink,
        String displayName,
        String school
    ) {}

}
