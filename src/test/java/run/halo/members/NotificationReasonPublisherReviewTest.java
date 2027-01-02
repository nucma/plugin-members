package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.notification.NotificationCenter;
import run.halo.members.NotificationReasonPublisher.AdminMemberSubmitNoticeReasonPublisher;
import run.halo.members.NotificationReasonPublisher.ClaimLinkNoticeReasonPublisher;
import run.halo.members.NotificationReasonPublisher.ReviewMemberOfflineNoticeReasonPublisher;
import run.halo.members.NotificationReasonPublisher.ReviewMemberRejectNoticeReasonPublisher;
import run.halo.members.NotificationReasonPublisher.ReviewMemberSubmitNoticeReasonPublisher;
import run.halo.members.NotificationReasonPublisher.UserMemberSubmitNoticeReasonPublisher;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.service.SettingConfigMember.BasicConfig;

/** 邮件投递失败不能吃掉后续通知，也不能让审核结果永远不再重试。 */
@ExtendWith(MockitoExtension.class)
class NotificationReasonPublisherReviewTest {

    @Mock
    private ExtensionClient client;
    @Mock
    private SettingConfigMember settingConfigMember;
    @Mock
    private NotificationCenter notificationCenter;
    @Mock
    private AdminMemberSubmitNoticeReasonPublisher adminPublisher;
    @Mock
    private UserMemberSubmitNoticeReasonPublisher userPublisher;
    @Mock
    private ReviewMemberSubmitNoticeReasonPublisher reviewSubmitPublisher;
    @Mock
    private ReviewMemberRejectNoticeReasonPublisher reviewRejectPublisher;
    @Mock
    private ReviewMemberOfflineNoticeReasonPublisher reviewOfflinePublisher;
    @Mock
    private ClaimLinkNoticeReasonPublisher claimLinkPublisher;
    @Mock
    private run.halo.members.service.NotificationOutboxStore outboxStore;

    private NotificationReasonPublisher publisher() {
        return new NotificationReasonPublisher(client, mock(run.halo.members.service.MemberDirectMailService.class), settingConfigMember, notificationCenter,
            outboxStore,
            adminPublisher, userPublisher, reviewSubmitPublisher, reviewRejectPublisher,
            reviewOfflinePublisher, claimLinkPublisher);
    }

    private static Member member(String status) {
        var metadata = new Metadata();
        metadata.setName("member-1");
        metadata.setAnnotations(new HashMap<>());
        var spec = new Member.MemberSpec();
        spec.setDisplayName("张三");
        spec.setQq("12345678");
        spec.setStatus(status);
        var member = new Member();
        member.setMetadata(metadata);
        member.setSpec(spec);
        return member;
    }

    private static BasicConfig config() {
        var cfg = new BasicConfig();
        cfg.setSendEmail(true);
        cfg.setEnableAdminNotification(true);
        cfg.setAdminUsername("admin");
        cfg.setAdminEmail("admin@nucma.cn");
        return cfg;
    }

    @Test
    void 审核邮件失败时只入outbox重试不回滚标记避免双发() {
        var member = member("REJECTED");
        when(settingConfigMember.getBasicConfig()).thenReturn(Mono.just(config()));
        when(client.fetch(eq(Member.class), eq("member-1"))).thenReturn(Optional.of(member));
        when(reviewRejectPublisher.publishReasonBy(any(), anyString()))
            .thenReturn(Mono.error(new RuntimeException("SMTP down")));

        assertThrows(RuntimeException.class,
            () -> publisher().handleReviewed(new ReviewMemberEvent(this, member)).block());

        assertTrue(member.getMetadata().getAnnotations()
            .containsKey(MemberConstant.MARK_AS_NOTIFIED), "标记保留，重试只由 outbox 单一通道负责");
        verify(outboxStore).enqueueMail(eq(MemberConstant.REVIEW_MEMBER_REJECT), anyMap(),
            eq("12345678@qq.com"));
        verify(client, times(1)).update(member);
    }

    @Test
    void 管理员通知失败不阻断用户通知() {
        var member = member("PENDING");
        when(settingConfigMember.getBasicConfig()).thenReturn(Mono.just(config()));
        when(adminPublisher.publishReasonBy(any(), anyString(), anyString(), anyString()))
            .thenReturn(Mono.error(new RuntimeException("admin notifier down")));
        when(userPublisher.publishReasonBy(any(), anyString())).thenReturn(Mono.empty());

        assertDoesNotThrow(() -> publisher().handleSubmitted(new MemberEvent(this, member)).block());

        verify(userPublisher).publishReasonBy(eq(member), eq("12345678@qq.com"));
    }

    @Test
    void 事件里的审核令牌明文只交给管理员通知() {
        var member = member("PENDING");
        String token = "member-1.ABCDEF";
        when(settingConfigMember.getBasicConfig()).thenReturn(Mono.just(config()));
        when(adminPublisher.publishReasonBy(any(), anyString(), anyString(), anyString()))
            .thenReturn(Mono.empty());
        when(userPublisher.publishReasonBy(any(), anyString())).thenReturn(Mono.empty());

        publisher().handleSubmitted(new MemberEvent(this, member, token)).block();

        verify(client, never()).update(any());
        verify(adminPublisher).publishReasonBy(eq(member), eq("admin"),
            eq("admin@nucma.cn"), eq(token));
    }
}
