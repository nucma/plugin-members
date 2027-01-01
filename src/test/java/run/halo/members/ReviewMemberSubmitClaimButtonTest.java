package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.members.service.ClaimTokenService;
import run.halo.members.service.MemberDirectMailService;

/**
 * 审核通过邮件的「补全好友链接」按钮：
 * 申请时没填 qm 链接的新成员才带按钮（并生成一次性认领令牌），已有链接的不生成也不带。
 */
class ReviewMemberSubmitClaimButtonTest {

    private final ExtensionClient client = mock(ExtensionClient.class);
    private final MemberDirectMailService mail = mock(MemberDirectMailService.class);
    private final NotificationReasonEmitter emitter = mock(NotificationReasonEmitter.class);
    private final ExternalLinkProcessor links = mock(ExternalLinkProcessor.class);
    private final ClaimTokenService tokens = mock(ClaimTokenService.class);

    private NotificationReasonPublisher.ReviewMemberSubmitNoticeReasonPublisher publisher() {
        return new NotificationReasonPublisher.ReviewMemberSubmitNoticeReasonPublisher(
            client, mail, emitter, links, tokens);
    }

    private static Member member(String friendLink) {
        var metadata = new Metadata();
        metadata.setName("member-1");
        metadata.setAnnotations(new java.util.HashMap<>());
        var spec = new Member.MemberSpec();
        spec.setDisplayName("张三");
        spec.setQq("12345678");
        spec.setStatus("APPROVED");
        spec.setQqFriendLink(friendLink);
        var member = new Member();
        member.setMetadata(metadata);
        member.setSpec(spec);
        return member;
    }

    @Test
    void 没有链接的成员通过邮件带上补全按钮与一次性令牌() {
        when(links.processLink("/members")).thenReturn("https://nucma.cn/members");
        when(links.processLink("/claim?token=tok123")).thenReturn("https://nucma.cn/claim?token=tok123");
        when(tokens.generateToken("member-1", null)).thenReturn(Mono.just("tok123"));
        when(mail.send(eq("review-member-submit"), anyMap(), eq("12345678@qq.com")))
            .thenReturn(Mono.empty());

        publisher().publishReasonBy(member(null), "12345678@qq.com").block();

        verify(tokens).generateToken("member-1", null);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(mail).send(eq("review-member-submit"), captor.capture(), eq("12345678@qq.com"));
        Map<String, Object> attrs = captor.getValue();
        String button = String.valueOf(attrs.get("claimButtonHtml"));
        assertTrue(button.contains("https://nucma.cn/claim?token=tok123"), button);
        assertTrue(button.contains("补全好友链接"), button);
        assertTrue(String.valueOf(attrs.get("claimUrlText")).contains("https://nucma.cn/claim?token=tok123"));
    }

    @Test
    void 已有qm链接的成员不生成令牌也不带补全按钮() {
        when(links.processLink("/members")).thenReturn("https://nucma.cn/members");
        when(mail.send(eq("review-member-submit"), anyMap(), eq("12345678@qq.com")))
            .thenReturn(Mono.empty());

        publisher().publishReasonBy(member("https://qm.qq.com/q/abc"), "12345678@qq.com").block();

        verify(tokens, never()).generateToken(any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(mail).send(eq("review-member-submit"), captor.capture(), eq("12345678@qq.com"));
        Map<String, Object> attrs = captor.getValue();
        assertEquals("", attrs.get("claimButtonHtml"));
        assertEquals("", attrs.get("claimUrlText"));
        assertFalse(String.valueOf(attrs.get("claimButtonHtml")).contains("补全"));
    }
}
