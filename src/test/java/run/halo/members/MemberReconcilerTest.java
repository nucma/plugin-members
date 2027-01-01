package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.SUBMISSION_NOTIFICATION_SENT;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_SENT;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN_AT;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.Metadata;
import run.halo.app.notification.NotificationCenter;
import run.halo.members.finders.impl.MemberFinderImpl;

class MemberReconcilerTest {

    @Test
    void onlyExplicitlyPendingSubmissionCanTriggerNotification() {
        var existingMember = memberWithAnnotations(new HashMap<>());
        assertFalse(MemberReconciler.tryMarkSubmissionAsNotified(existingMember));

        var submittedMember = memberWithAnnotations(new HashMap<>());
        submittedMember.getMetadata().getAnnotations()
            .put(SUBMISSION_NOTIFICATION, SUBMISSION_NOTIFICATION_PENDING);

        assertTrue(MemberReconciler.tryMarkSubmissionAsNotified(submittedMember));
        assertEquals(SUBMISSION_NOTIFICATION_SENT,
            submittedMember.getMetadata().getAnnotations().get(SUBMISSION_NOTIFICATION));
        assertFalse(MemberReconciler.tryMarkSubmissionAsNotified(submittedMember));
    }

    @Test
    void onlyExplicitReviewTransitionCanTriggerNotification() {
        var existingMember = memberWithAnnotations(new HashMap<>());
        assertFalse(MemberReconciler.tryConsumeReviewNotification(existingMember));

        var reviewedMember = memberWithAnnotations(new HashMap<>());
        reviewedMember.getMetadata().getAnnotations()
            .put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_PENDING);

        assertTrue(MemberReconciler.tryConsumeReviewNotification(reviewedMember));
        assertEquals(REVIEW_NOTIFICATION_SENT,
            reviewedMember.getMetadata().getAnnotations().get(REVIEW_NOTIFICATION));
        assertFalse(MemberReconciler.tryConsumeReviewNotification(reviewedMember));
    }

    @Test
    void adminStationAndEmailSubscriptionsUseDifferentIdentities() {
        var notificationCenter = mock(NotificationCenter.class);
        when(notificationCenter.subscribe(any(), any())).thenReturn(Mono.just(new Subscription()));
        var reconciler = new MemberReconciler(mock(run.halo.app.extension.ExtensionClient.class),
            mock(org.springframework.context.ApplicationEventPublisher.class), notificationCenter,
            mock(run.halo.members.service.SettingConfigMember.class), mock(MemberFinderImpl.class),
            mock(run.halo.members.service.NotificationOutboxStore.class));

        reconciler.adminNoticeSubscription("admin", "member-new");
        reconciler.adminEmailSubscription("admin@example.com");

        // 仅管理员站内通知走订阅，匿名邮箱不再订阅他人 Reason；且订阅带精确 expression（HALO-053/244）
        var subscriberCaptor = ArgumentCaptor.forClass(Subscription.Subscriber.class);
        var interestCaptor = ArgumentCaptor.forClass(Subscription.InterestReason.class);
        verify(notificationCenter)
            .subscribe(subscriberCaptor.capture(), interestCaptor.capture());
        assertEquals(run.halo.app.notification.UserIdentity.of("admin").name(),
            subscriberCaptor.getValue().getName());
        assertEquals("props.adminUsername == 'admin' && props.memberName == 'member-new'",
            interestCaptor.getValue().getExpression());
    }


    @Test
    void pendingSubmissionGetsReviewTokenInSameUpdateAsNotificationMarker() {
        var annotations = new HashMap<String, String>();
        annotations.put(SUBMISSION_NOTIFICATION, SUBMISSION_NOTIFICATION_PENDING);
        var member = memberWithAnnotations(annotations);
        member.getMetadata().setName("member-new");
        var spec = new Member.MemberSpec();
        spec.setStatus("PENDING");
        spec.setQq("12345678");
        member.setSpec(spec);

        var client = mock(run.halo.app.extension.ExtensionClient.class);
        when(client.fetch(Member.class, "member-new")).thenReturn(Optional.of(member));
        var notificationCenter = mock(NotificationCenter.class);
        when(notificationCenter.subscribe(any(), any())).thenReturn(Mono.just(new Subscription()));
        var settings = mock(run.halo.members.service.SettingConfigMember.class);
        var config = new run.halo.members.service.SettingConfigMember.BasicConfig();
        config.setSendEmail(true);
        config.setEnableAdminNotification(true);
        config.setAdminUsername("admin");
        config.setAdminEmail("admin@nucma.cn");
        when(settings.getBasicConfig()).thenReturn(Mono.just(config));
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);

        new MemberReconciler(client, events, notificationCenter, settings,
            mock(MemberFinderImpl.class), mock(run.halo.members.service.NotificationOutboxStore.class))
            .reconcile(new run.halo.app.extension.controller.Reconciler.Request("member-new"));

        String digest = annotations.get(SUBMIT_REVIEW_TOKEN);
        assertNotNull(digest);
        assertTrue(digest.matches("[0-9a-f]{64}"));
        assertNotNull(annotations.get(SUBMIT_REVIEW_TOKEN_AT));
        var eventCaptor = ArgumentCaptor.forClass(MemberEvent.class);
        org.mockito.Mockito.verify(events).publishEvent(eventCaptor.capture());
        assertTrue(eventCaptor.getValue().getReviewToken().startsWith("member-new."));
        verify(client).update(member);
    }

    /**
     * F12：撤回审核完成后的状态恢复原本写在 addFinalizers 成功分支里，
     * 只有「本次刚补上 finalizer」才会进入；已有 finalizer 的成员永远走不到。
     * 这个用例把现状锁住：状态保持 WITHDRAW_REQUESTED，且不产生任何写入。
     */
    @Test
    void withdrawRequestedWithExistingFinalizerKeepsStatus() {
        var annotations = new HashMap<String, String>();
        annotations.put(REVIEW_NOTIFICATION, REVIEW_NOTIFICATION_PENDING);
        annotations.put("member.plugin.halo.run/withdraw-reviewed-at", "2026-01-01T00:00:00Z");
        annotations.put("member.plugin.halo.run/status-before-withdraw", "APPROVED");

        var member = memberWithAnnotations(annotations);
        member.getMetadata().setName("member-old");
        member.getMetadata().setFinalizers(
            new java.util.LinkedHashSet<>(List.of(
                run.halo.members.MemberConstant.FINALIZER_NAME)));
        var spec = new Member.MemberSpec();
        spec.setStatus("WITHDRAW_REQUESTED");
        spec.setQq("12345678");
        member.setSpec(spec);

        var client = mock(run.halo.app.extension.ExtensionClient.class);
        when(client.fetch(Member.class, "member-old")).thenReturn(Optional.of(member));
        var reconciler = new MemberReconciler(client,
            mock(org.springframework.context.ApplicationEventPublisher.class),
            mock(NotificationCenter.class),
            mock(run.halo.members.service.SettingConfigMember.class),
            mock(MemberFinderImpl.class),
            mock(run.halo.members.service.NotificationOutboxStore.class));

        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request(
            "member-old"));

        assertEquals("WITHDRAW_REQUESTED", member.getSpec().getStatus());
        assertFalse(result.reEnqueue());
        verify(client, never()).update(any());
    }
    private Member memberWithAnnotations(HashMap<String, String> annotations) {
        var member = new Member();
        var metadata = new Metadata();
        metadata.setAnnotations(annotations);
        member.setMetadata(metadata);
        return member;
    }
}
