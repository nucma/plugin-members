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
    void 真实模板所有三元都渲染干净含无花括号写法() {
        // 回归防护：模板 HTML 里的 [($...)] 无花括号三元若漏处理会原样残留到邮件正文。
        String html = MemberDirectMailService.render(
            "<p>[(${reviewResult == 'APPROVED' ? '已通过' : '未通过'})]</p>"
            + "<p>[(${reviewResult == 'APPROVED' ? '已通过，成员已下架' : '未通过'})]</p>"
            + "<p>[($reviewResult == 'APPROVED' ? '已通过，成员已下架' : '未通过')]</p>"
            + "<p>[(${reviewResult == 'APPROVED' ? '' : '驳回理由：' + rejectReason})]</p>"
            + "<p>[($reviewResult == 'APPROVED' ? '' : '驳回理由：' + rejectReason)]</p>"
            + "<p>[(${reviewResult == 'APPROVED' ? '您的下架申请已通过，成员信息已下架。' : '您的下架申请未通过，成员信息保持不变。')})]</p>"
            + "<p>[(${approveUrl != null and approveUrl != '' ? '通过申请（免登录）：' + approveUrl : ''})]</p>",
            Map.of("reviewResult", "REJECTED", "rejectReason", "信息不符", "approveUrl", ""));
        assertTrue(html.contains("未通过"), html);
        assertTrue(html.contains("驳回理由：信息不符"), html);
        assertTrue(html.contains("您的下架申请未通过，成员信息保持不变。"), html);
        assertFalse(html.contains("[("), "不得残留任何模板占位符: " + html);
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
