package run.halo.members.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 头像只有「QQ 官方头像」一个来源：这里的拼接规则是公开卡片与邮件的唯一入口，
 * 拼错会让整站成员头像集体 404。
 */
class AvatarUtilsTest {

    @Test
    @DisplayName("按 QQ 号拼出 640 尺寸的官方头像地址")
    void buildsQqAvatar() {
        assertEquals("https://q1.qlogo.cn/g?b=qq&nk=10001&s=640",
            AvatarUtils.defaultQqAvatar("10001"));
    }

    @Test
    @DisplayName("QQ 号前后的空白要去掉，否则头像地址会带空格而 404")
    void trimsQq() {
        assertEquals("https://q1.qlogo.cn/g?b=qq&nk=10001&s=640",
            AvatarUtils.defaultQqAvatar("  10001  "));
    }

    @Test
    @DisplayName("QQ 号为空或 null 时不给地址，前端回退到字形占位")
    void returnsNullForBlankQq() {
        assertNull(AvatarUtils.defaultQqAvatar(null));
        assertNull(AvatarUtils.defaultQqAvatar(""));
        assertNull(AvatarUtils.defaultQqAvatar("   "));
    }

    @Test
    @DisplayName("非纯数字的 QQ 号也要按 URL 编码拼进地址，不能直接字符串相加")
    void encodesQqValue() {
        assertEquals("https://q1.qlogo.cn/g?b=qq&nk=a%26b&s=640",
            AvatarUtils.defaultQqAvatar("a&b"));
    }
}
