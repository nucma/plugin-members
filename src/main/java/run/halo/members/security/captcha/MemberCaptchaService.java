package run.halo.members.security.captcha;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import run.halo.members.utils.RequestUtils;

/**
 * Issue and verification facade used by the anonymous member application endpoint.
 *
 * <p>Every challenge is bound to the purpose of the flow that requested it and to the client
 * IP, so an answer cannot be replayed across flows or from another address.
 *
 * @author Sky
 * @since 1.5.0
 */
@Component
public class MemberCaptchaService {

    /** 申请提交/发码流程。 */
    public static final String PURPOSE_APPLY = "apply";
    /** QQ 解析流程。 */
    public static final String PURPOSE_QQ_RESOLVE = "qq-resolve";
    /** 成员认领流程。 */
    public static final String PURPOSE_CLAIM = "claim";
    /** 下架申请流程。 */
    public static final String PURPOSE_WITHDRAW = "withdraw";

    private final MemberCaptchaGenerationLimiter limiter;
    private final MemberCaptchaGenerator generator;
    private final MemberCaptchaStore store;
    private final MemberCaptchaRenderGate renderGate;

    public MemberCaptchaService(MemberCaptchaGenerationLimiter limiter,
        MemberCaptchaGenerator generator, MemberCaptchaStore store,
        MemberCaptchaRenderGate renderGate) {
        this.limiter = limiter;
        this.generator = generator;
        this.store = store;
        this.renderGate = renderGate;
    }

    public Mono<IssueResult> issue(ServerRequest request, String previousIdentifier) {
        return issue(request, previousIdentifier, "");
    }

    public Mono<IssueResult> issue(ServerRequest request, String previousIdentifier,
        String purpose) {
        // 先验单 IP 额度再扣全站额度：否则一个 IP 刷满自己 10 张/分后仍继续扣全站额度，
        // 240 张/分被单个来源烧光，其他正常用户一起被全局限流。
        String clientIp = clientIpOf(request);
        var admission = limiter.admit(request);
        if (!admission.allowed()) {
            return Mono.just(IssueResult.rateLimited(admission.retryAfterSeconds()));
        }
        var global = limiter.admitGlobal();
        if (!global.allowed()) {
            limiter.refund(clientIp, admission.windowStart());
            return Mono.just(IssueResult.rateLimited(global.retryAfterSeconds()));
        }
        return renderGate.execute(() -> {
                var generated = generator.generate();
                String identifier = store.issue(purpose, clientIp, generated.answer(),
                    previousIdentifier);
                return IssueResult.issued(identifier, generated.png());
            })
            .doOnError(error -> {
                limiter.refund(clientIp, admission.windowStart());
                limiter.refundGlobal(global.windowStart());
            })
            .onErrorResume(Exception.class,
                error -> Mono.just(IssueResult.unavailable()));
    }

    public boolean verifyChallenge(String identifier, String submittedAnswer) {
        return store.verifyAndConsume(identifier, submittedAnswer);
    }

    public boolean verifyChallenge(String purpose, String clientIp, String identifier,
        String submittedAnswer) {
        return store.verifyAndConsume(purpose, clientIp, identifier, submittedAnswer);
    }

    public boolean verifyChallenge(String purpose, ServerRequest request, String identifier,
        String submittedAnswer) {
        return store.verifyAndConsume(purpose, clientIpOf(request), identifier, submittedAnswer);
    }

    private static String clientIpOf(ServerRequest request) {
        if (request == null) {
            return "";
        }
        try {
            return RequestUtils.getClientIP(request);
        } catch (RuntimeException error) {
            return "";
        }
    }

    public enum IssueStatus {
        ISSUED,
        RATE_LIMITED,
        UNAVAILABLE
    }

    public record IssueResult(
        IssueStatus status,
        String identifier,
        byte[] png,
        long expiresInSeconds,
        long retryAfterSeconds
    ) {

        private static IssueResult issued(String identifier, byte[] png) {
            return new IssueResult(IssueStatus.ISSUED, identifier, png,
                MemberCaptchaStore.CHALLENGE_TTL.toSeconds(), 0);
        }

        private static IssueResult rateLimited(long retryAfterSeconds) {
            return new IssueResult(IssueStatus.RATE_LIMITED, null, null, 0,
                retryAfterSeconds);
        }

        private static IssueResult unavailable() {
            return new IssueResult(IssueStatus.UNAVAILABLE, null, null, 0, 0);
        }
    }
}
