package run.halo.members.service;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemberDirectMailServiceRenderTest {

    @Test
    void 模板内联表达式按变量渲染() {
        String html = MemberDirectMailService.render(
            "<p>[(${displayName})] 的验证码是 [(${code})]，[(${autoApproved ? '已自动通过' : '待审核'})]</p>",
            Map.of("displayName", "张三", "code", "123456", "autoApproved", false));
        assertTrue(html.contains("张三"), html);
        assertTrue(html.contains("123456"), html);
        assertTrue(html.contains("待审核"), html);
        assertFalse(html.contains("[("), html);
    }

    @Test
    void thText属性也能渲染() {
        String html = MemberDirectMailService.render(
            "<td th:text=\"${school}\">旧值</td>",
            Map.of("school", "重庆市第八中学校"));
        assertTrue(html.contains("重庆市第八中学校"), html);
    }

    @Test
    void 补全按钮占位符原样插入或留空() {
        String html = MemberDirectMailService.render(
            "<div>[(${claimButtonHtml})]</div>",
            Map.of("claimButtonHtml", "<a href=\"https://x/claim?token=t\">补全好友链接</a>",
                "claimUrlText", ""));
        assertTrue(html.contains("<a href=\"https://x/claim?token=t\">补全好友链接</a>"), html);

        String empty = MemberDirectMailService.render(
            "<div>[(${claimButtonHtml})]</div>",
            Map.of("claimButtonHtml", "", "claimUrlText", ""));
        assertEquals("<div></div>", empty);
    }
}
