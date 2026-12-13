package run.halo.members.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.members.Member;

/**
 * 认领验证码收件地址的归属规则。
 *
 * <p>回归的是接管类漏洞：发码与校验原本都接受匿名请求方自填的邮箱，
 * 只要知道成员公开的 QQ 号，就能把验证码发到自己信箱并通过校验，改写该成员资料。
 *
 * <p>0.0.36 起直接取消自定义邮箱：收件地址只能由服务端从 QQ 号推导，
 * 请求里带任何邮箱都不再影响结果。
 */
class MemberClaimVerificationEmailTest {

    private static Member member(String email, String qq) {
        Member member = new Member();
        Member.MemberSpec spec = new Member.MemberSpec();
        spec.setEmail(email);
        spec.setQq(qq);
        member.setSpec(spec);
        return member;
    }

    @Test
    @DisplayName("一律发 QQ 邮箱：即使登记了别的邮箱，也只发 QQ 邮箱")
    void prefersQqMailbox() {
        assertEquals("10001@qq.com",
            MemberClaimEndpoint.claimVerificationEmail(
                member("Owner@Example.com", "10001"), "10001"));
    }

    @Test
    @DisplayName("QQ 号无法拼出邮箱时回退到成员登记邮箱，避免老数据永久无法认领")
    void fallsBackToRegisteredEmailWhenQqInvalid() {
        assertEquals("owner@example.com",
            MemberClaimEndpoint.claimVerificationEmail(
                member("Owner@Example.com", "not-a-qq"), "not-a-qq"));
    }

    @Test
    @DisplayName("登记邮箱统一规范化（小写、去空格），避免同一邮箱被当成两个 key")
    void normalizesRegisteredEmail() {
        assertEquals("owner@example.com",
            MemberClaimEndpoint.claimVerificationEmail(
                member("  Owner@Example.COM  ", "not-a-qq"), "not-a-qq"));
    }

    @Test
    @DisplayName("成员无任何可用邮箱时返回空串，由调用方拒绝而不是跳过校验")
    void returnsEmptyWhenNoMailboxAvailable() {
        assertEquals("",
            MemberClaimEndpoint.claimVerificationEmail(
                member(null, "not-a-qq"), "not-a-qq"));
        assertEquals("",
            MemberClaimEndpoint.claimVerificationEmail(
                member("   ", ""), ""));
    }
}
