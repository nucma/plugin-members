package run.halo.members.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReviewTokenUtilTest {

    @Test
    @DisplayName("token 携带成员名前缀，且每次生成都不同")
    void generatesUniqueToken() {
        String first = ReviewTokenUtil.newToken("member-1");
        String second = ReviewTokenUtil.newToken("member-1");

        assertTrue(first.startsWith("member-1."));
        assertTrue(first.substring("member-1.".length()).length() >= 32);
        assertNotEquals(first, second);
    }

    @Test
    @DisplayName("摘要稳定；不同 token 摘要不同")
    void hashesToken() {
        String token = ReviewTokenUtil.newToken("member-1");

        assertEquals(ReviewTokenUtil.sha256(token), ReviewTokenUtil.sha256(token));
        assertEquals(64, ReviewTokenUtil.sha256(token).length());
        assertNotEquals(ReviewTokenUtil.sha256(token),
            ReviewTokenUtil.sha256(ReviewTokenUtil.newToken("member-1")));
    }

    @Test
    @DisplayName("从 token 还原成员名；非法 token 返回空串")
    void extractsMemberName() {
        String token = ReviewTokenUtil.newToken("member-1");

        assertEquals("member-1", ReviewTokenUtil.memberName(token));
        assertEquals("", ReviewTokenUtil.memberName("no-dot"));
        assertEquals("", ReviewTokenUtil.memberName(null));
        assertEquals("", ReviewTokenUtil.memberName("  "));
    }
}
