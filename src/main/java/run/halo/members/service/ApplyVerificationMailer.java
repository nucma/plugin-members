package run.halo.members.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;
import run.halo.members.MemberConstant;

/**
 * 投递成员申请的邮箱验证码。
 *
 * <p>走和下架验证码、认领验证码同一条链路：先给收件地址建一条订阅关系，再 emit 通知原因，
 * 由 Halo 通知中心的邮件通知器真正发信。插件自己不发 SMTP，站点只需要在
 * 「系统 → 通知 → 邮件通知」里配一次，三处验证码共用。</p>
 *
 * <p>顺序不能反：通知中心按订阅关系投递，先 emit 再 subscribe 这一封就丢了。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApplyVerificationMailer {

    /**
     * 通知中心是外部依赖，卡住时无上限等待会占满共享的 boundedElastic 线程，
     * 给一个固定上限：超时就放弃这封信，由调用方回滚验证码。
     */
    static final Duration NOTIFY_TIMEOUT = Duration.ofSeconds(10);

    private final NotificationReasonEmitter notificationReasonEmitter;
    private final NotificationCenter notificationCenter;
    private final ExternalLinkProcessor externalLinkProcessor;

    /**
     * 发送申请验证码。
     *
     * @param token 申请令牌，仅用于给这条通知一个稳定的标识
     * @param email 收件邮箱
     * @param displayName 申请人填写的账号名称
     * @param code 6 位数字验证码
     */
    public Mono<Void> send(String token, String email, String displayName, String code) {
        if (StringUtils.isBlank(email)) {
            return Mono.error(new IllegalArgumentException("收件邮箱不能为空"));
        }
        String url = externalLinkProcessor.processLink("/members");
        var subject = Reason.Subject.builder()
            .apiVersion("member.plugin.halo.run/v1alpha1")
            .kind("Member")
            .name("apply-" + token)
            .title(StringUtils.defaultIfBlank(displayName, "成员申请"))
            .url(url)
            .build();
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("email", email);
        attrs.put("displayName", StringUtils.defaultIfBlank(displayName, "同学"));
        attrs.put("code", code);
        var interestReason = new Subscription.InterestReason();
        interestReason.setReasonType(MemberConstant.USER_MEMBER_APPLY_CODE);
        interestReason.setExpression("props.email == '%s'".formatted(escape(email)));
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());
        return notificationCenter.subscribe(subscriber, interestReason)
            .then(notificationReasonEmitter.emit(MemberConstant.USER_MEMBER_APPLY_CODE,
                builder -> builder.attributes(attrs)
                    .author(UserIdentity.anonymousWithEmail(email))
                    .subject(subject)
            ))
            .timeout(NOTIFY_TIMEOUT);
    }

    /** 订阅表达式里的单引号要成对转义，否则邮箱里带引号就能改掉整条表达式。 */
    private static String escape(String value) {
        return value.replace("'", "''");
    }
}
