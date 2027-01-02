package run.halo.members.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static run.halo.members.MemberConstant.ADMIN_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.REVIEW_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.USER_MEMBER_SUBMIT;
import static run.halo.members.MemberConstant.USER_MEMBER_WITHDRAW_CODE;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.notification.Subscription;

/** HALO-244：一次性清理历史匿名成员订阅，保留管理员精确订阅。 */
class NotificationOutboxStoreTest {

    @Test
    void legacyAnonymousMemberSubscriptionsAreCleaned() {
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#support@nucma.cn", REVIEW_MEMBER_SUBMIT, null)));
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#2678767045@qq.com", USER_MEMBER_SUBMIT,
                "props.email == '2678767045@qq.com'")));
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#support@nucma.cn", ADMIN_MEMBER_SUBMIT, null)));
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#support@nucma.cn", "user-member-apply-code", null)));
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#12345678@qq.com", USER_MEMBER_WITHDRAW_CODE, null)));
        assertTrue(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#support@nucma.cn", "admin-member-claim-profile",
                "props.adminUsername == 'admin'")));
    }

    @Test
    void outboxJobSerializesWithoutJavaTimeModule() throws Exception {
        var job = new NotificationOutboxStore.OutboxJob("mail", ADMIN_MEMBER_SUBMIT,
            "admin@example.com", "", "member-1", java.util.Map.of("memberName", "member-1"), "");
        var mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(java.util.List.of(job));
        var restored = mapper.readValue(json,
            new com.fasterxml.jackson.core.type.TypeReference<
                java.util.List<NotificationOutboxStore.OutboxJob>>() {});
        assertTrue(restored.size() == 1);
        assertFalse(restored.get(0).createdAt() == null);
        assertFalse(restored.get(0).withIncreasedAttempts().attempts() == 0);
    }

    @Test
    void adminAndUnrelatedSubscriptionsArePreserved() {
        assertFalse(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("admin", ADMIN_MEMBER_SUBMIT, "props.adminUsername == 'admin'")));
        assertFalse(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("admin", ADMIN_MEMBER_SUBMIT,
                "props.adminUsername == 'admin' && props.memberName == '张三'")));
        assertFalse(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(
            subscription("anonymousUser#support@nucma.cn", "new-comment-on-post", null)));
        assertFalse(NotificationOutboxStore.isLegacyAnonymousMemberSubscription(null));
    }

    private static Subscription subscription(String user, String reasonType, String expression) {
        var sub = new Subscription();
        var spec = new Subscription.Spec();
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(user);
        spec.setSubscriber(subscriber);
        var reason = new Subscription.InterestReason();
        reason.setReasonType(reasonType);
        reason.setExpression(expression);
        spec.setReason(reason);
        sub.setSpec(spec);
        return sub;
    }
}
