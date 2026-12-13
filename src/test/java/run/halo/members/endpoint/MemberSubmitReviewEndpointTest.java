package run.halo.members.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;
import run.halo.members.finders.impl.MemberFinderImpl;
import run.halo.members.utils.ReviewTokenUtil;

import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION;
import static run.halo.members.MemberConstant.REVIEW_NOTIFICATION_PENDING;
import static run.halo.members.MemberConstant.SUBMIT_REJECT_REASON;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_ACTION;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN;
import static run.halo.members.MemberConstant.SUBMIT_REVIEW_TOKEN_AT;

class MemberSubmitReviewEndpointTest {

    private static final String PATH = "/plugins/PluginMembers/submit/review";

    private static Member member() {
        var metadata = new Metadata();
        metadata.setName("member-1");
        metadata.setAnnotations(new HashMap<>());
        var spec = new Member.MemberSpec();
        spec.setDisplayName("张三");
        spec.setSchool("潍坊学院");
        spec.setQq("12345678");
        spec.setStatus("PENDING");
        var member = new Member();
        member.setMetadata(metadata);
        member.setSpec(spec);
        return member;
    }

    private static Member memberWithToken(String token, String issuedAt) {
        var member = member();
        var annotations = MetadataUtil.nullSafeAnnotations(member);
        annotations.put(SUBMIT_REVIEW_TOKEN, ReviewTokenUtil.sha256(token));
        annotations.put(SUBMIT_REVIEW_TOKEN_AT, issuedAt == null
            ? Instant.now().toString() : issuedAt);
        return member;
    }

    private static WebTestClient client(Member member, ReactiveExtensionClient extensionClient,
                                        MemberFinderImpl memberFinder) {
        when(extensionClient.fetch(eq(Member.class), eq("member-1")))
            .thenReturn(Mono.just(member));
        when(extensionClient.update(any(Member.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var endpoint = new MemberSubmitReviewEndpoint(extensionClient, memberFinder);
        return WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();
    }

    @Test
    @DisplayName("GET 只渲染审核页：展示申请信息，不消费 token、不写状态")
    void getIsReadOnly() {
        String token = ReviewTokenUtil.newToken("member-1");
        var extensionClient = mock(ReactiveExtensionClient.class);
        var memberFinder = mock(MemberFinderImpl.class);
        var web = client(memberWithToken(token, null), extensionClient, memberFinder);

        String body = web.get().uri(uri -> uri.path(PATH).queryParam("token", token).build())
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("张三"), body);
        assertTrue(body.contains("潍坊学院"), body);
        assertTrue(body.contains("通过申请"), body);
        assertTrue(body.contains("确认驳回"), body);
        verify(extensionClient, never()).update(any(Member.class));
        verify(memberFinder, never()).evictCache();
    }

    @Test
    @DisplayName("POST 通过：改为 APPROVED、标记待通知、token 立即作废")
    void approveConsumesToken() {
        String token = ReviewTokenUtil.newToken("member-1");
        var member = memberWithToken(token, null);
        var extensionClient = mock(ReactiveExtensionClient.class);
        var memberFinder = mock(MemberFinderImpl.class);
        var web = client(member, extensionClient, memberFinder);

        String body = web.post().uri(PATH)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("token=" + token + "&action=approve")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("已通过"), body);
        assertEquals("APPROVED", member.getSpec().getStatus());
        var annotations = member.getMetadata().getAnnotations();
        assertEquals("APPROVED", annotations.get(SUBMIT_REVIEW_ACTION));
        assertEquals(REVIEW_NOTIFICATION_PENDING, annotations.get(REVIEW_NOTIFICATION));
        assertFalse(annotations.containsKey(SUBMIT_REVIEW_TOKEN));
        assertFalse(annotations.containsKey(SUBMIT_REVIEW_TOKEN_AT));
        verify(extensionClient, times(1)).update(member);
        verify(memberFinder).evictCache();
    }

    @Test
    @DisplayName("POST 驳回：理由写入注解并发给申请人，token 立即作废")
    void rejectConsumesToken() {
        String token = ReviewTokenUtil.newToken("member-1");
        var member = memberWithToken(token, null);
        var extensionClient = mock(ReactiveExtensionClient.class);
        var web = client(member, extensionClient, mock(MemberFinderImpl.class));

        String body = web.post().uri(PATH)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("token=" + token + "&action=reject&reason=" + "资料不完整")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("已驳回"), body);
        assertEquals("REJECTED", member.getSpec().getStatus());
        var annotations = member.getMetadata().getAnnotations();
        assertEquals("资料不完整", annotations.get(SUBMIT_REJECT_REASON));
        assertEquals(REVIEW_NOTIFICATION_PENDING, annotations.get(REVIEW_NOTIFICATION));
        assertFalse(annotations.containsKey(SUBMIT_REVIEW_TOKEN));
    }

    @Test
    @DisplayName("token 一次性：通过后重放同一链接只看到失效页")
    void tokenCannotBeReused() {
        String token = ReviewTokenUtil.newToken("member-1");
        var member = memberWithToken(token, null);
        var extensionClient = mock(ReactiveExtensionClient.class);
        var web = client(member, extensionClient, mock(MemberFinderImpl.class));

        web.post().uri(PATH)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("token=" + token + "&action=approve")
            .exchange().expectStatus().isOk();

        String replay = web.post().uri(PATH)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("token=" + token + "&action=approve")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(replay.contains("链接已失效"), replay);
        verify(extensionClient, times(1)).update(member);
    }

    @Test
    @DisplayName("14 天过期链接不可审核")
    void expiredTokenIsRejected() {
        String token = ReviewTokenUtil.newToken("member-1");
        var expiredAt = Instant.now().minus(Duration.ofDays(15)).toString();
        var extensionClient = mock(ReactiveExtensionClient.class);
        var web = client(memberWithToken(token, expiredAt), extensionClient,
            mock(MemberFinderImpl.class));

        String body = web.get().uri(uri -> uri.path(PATH).queryParam("token", token).build())
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("链接已失效"), body);
        assertTrue(body.contains("14 天有效期"), body);
        verify(extensionClient, never()).update(any(Member.class));
    }

    @Test
    @DisplayName("token 与成员不匹配时不得审核")
    void mismatchedTokenIsRejected() {
        var extensionClient = mock(ReactiveExtensionClient.class);
        var web = client(memberWithToken(ReviewTokenUtil.newToken("member-1"), null),
            extensionClient, mock(MemberFinderImpl.class));

        String body = web.get().uri(uri -> uri.path(PATH)
                .queryParam("token", ReviewTokenUtil.newToken("member-1")).build())
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("链接已失效"), body);
        assertTrue(body.contains("不匹配"), body);
        verify(extensionClient, never()).update(any(Member.class));
    }

    @Test
    @DisplayName("驳回理由为空只回显审核页，不消费 token")
    void rejectRequiresReason() {
        String token = ReviewTokenUtil.newToken("member-1");
        var member = memberWithToken(token, null);
        var extensionClient = mock(ReactiveExtensionClient.class);
        var web = client(member, extensionClient, mock(MemberFinderImpl.class));

        String body = web.post().uri(PATH)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("token=" + token + "&action=reject")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertTrue(body.contains("驳回理由不能为空"), body);
        assertEquals("PENDING", member.getSpec().getStatus());
        assertTrue(member.getMetadata().getAnnotations().containsKey(SUBMIT_REVIEW_TOKEN));
        verify(extensionClient, never()).update(any(Member.class));
    }
}
