package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 邮件链接能点下去的前提：模板有按钮，匿名角色放行了 POST。 */
class SubmitReviewContractTest {

    private static String resource(String path) throws IOException {
        try (var stream = SubmitReviewContractTest.class.getResourceAsStream(path)) {
            assertNotNullStream(stream, path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void assertNotNullStream(java.io.InputStream stream, String path) {
        if (stream == null) {
            throw new AssertionError("缺少资源: " + path);
        }
    }

    @Test
    @DisplayName("管理员提交通知模板含免登录通过 / 驳回按钮")
    void adminTemplateHasReviewLinks() throws IOException {
        String yaml = resource("/extensions/notification-templates.yaml");
        assertTrue(yaml.contains("template-admin-member-submit"), yaml);
        assertTrue(yaml.contains("approveUrl"), yaml);
        assertTrue(yaml.contains("rejectUrl"), yaml);
        assertTrue(yaml.contains("免登录"), yaml);
        assertTrue(yaml.contains("点开是审核页，页面上再确认才会生效"), yaml);
    }

    @Test
    @DisplayName("匿名角色放行 plugins/submit 的 create，且没有非法的 get+post 规则")
    void roleTemplateAllowsAnonymousSubmitReview() throws IOException {
        String yaml = resource("/extensions/roleTemplate.yaml");
        assertTrue(yaml.contains("resources: [ \"plugins/submit\" ]"), yaml);
        assertTrue(yaml.contains("resourceNames: [ \"PluginMembers\" ]"), yaml);
        assertFalse(yaml.contains("verbs: [ \"get\", \"post\" ]"), yaml);
    }
}
