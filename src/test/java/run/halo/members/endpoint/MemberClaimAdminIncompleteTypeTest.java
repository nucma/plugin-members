package run.halo.members.endpoint;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MemberClaimAdminIncompleteTypeTest {

    @Test
    @DisplayName("补全管理区分 QQ 兜底可跳与完全无联系方式两类成员")
    void separatesFallbackFromUnreachable() {
        assertTrue(MemberClaimAdminEndpoint.matchesIncompleteType("12345678", "fallback"));
        assertFalse(MemberClaimAdminEndpoint.matchesIncompleteType("12345678", "unreachable"));

        assertTrue(MemberClaimAdminEndpoint.matchesIncompleteType("", "unreachable"));
        assertTrue(MemberClaimAdminEndpoint.matchesIncompleteType("123", "unreachable"));
        assertFalse(MemberClaimAdminEndpoint.matchesIncompleteType("", "fallback"));

        // 默认 all / 空 均返回全部未填主链接成员
        assertTrue(MemberClaimAdminEndpoint.matchesIncompleteType("12345678", null));
        assertTrue(MemberClaimAdminEndpoint.matchesIncompleteType("", "all"));

        assertTrue(MemberClaimAdminEndpoint.isValidIncompleteType("all"));
        assertTrue(MemberClaimAdminEndpoint.isValidIncompleteType("fallback"));
        assertTrue(MemberClaimAdminEndpoint.isValidIncompleteType("unreachable"));
        assertFalse(MemberClaimAdminEndpoint.isValidIncompleteType("bogus"));
    }
}
