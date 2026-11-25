package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 打包资源测试
 */
class PluginApplicationTest {

    @Test
    @DisplayName("插件描述文件会被打包")
    void pluginDescriptorShouldExist() {
        assertNotNull(PluginApplicationTest.class.getResource("/plugin.yaml"));
        assertNotNull(PluginApplicationTest.class.getResource("/logo.svg"));
    }

    @Test
    @DisplayName("扩展配置会被打包")
    void extensionDescriptorsShouldExist() {
        assertNotNull(PluginApplicationTest.class.getResource("/extensions/settings.yaml"));
        assertNotNull(PluginApplicationTest.class.getResource("/extensions/notification.yaml"));
        assertNotNull(PluginApplicationTest.class.getResource("/extensions/notification-templates.yaml"));
    }

    private static String resource(String path) throws IOException {
        try (var in = PluginApplicationTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path + " 未打包");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 取某个 kind 的所有 metadata.name（properties 里的 name 带 "- " 前缀，不会误取）。 */
    private static Set<String> names(String path, String kind) throws IOException {
        var result = new HashSet<String>();
        for (var doc : resource(path).split("\\n---\\s*\\n")) {
            if (!doc.contains("kind: " + kind)) {
                continue;
            }
            var matcher = Pattern.compile("(?m)^\\s*name:\\s*(\\S+)").matcher(doc);
            if (matcher.find()) {
                result.add(matcher.group(1));
            }
        }
        return result;
    }

    @Test
    @DisplayName("验证码邮件标题直接带码，收件通知里不用点开邮件")
    void codeMailsShowCodeInSubject() throws IOException {
        var templates = resource("/extensions/notification-templates.yaml");
        for (var name : List.of("template-user-member-withdraw-code",
            "template-user-member-apply-code", "template-user-member-claim-code")) {
            var doc = "";
            for (var candidate : templates.split("\\n---\\s*\\n")) {
                if (candidate.contains("name: " + name)) {
                    doc = candidate;
                    break;
                }
            }
            assertTrue(doc.contains("[(${code})]") && doc.contains("title:"),
                name + " 的标题必须带验证码");
            var hasCodeInTitle = doc.lines()
                .filter(line -> line.trim().startsWith("title:"))
                .anyMatch(line -> line.contains("[(${code})]"));
            assertTrue(hasCodeInTitle,
                name + " 的 title 字段本身要带验证码，不能只在正文里");
        }
    }

    @Test
    @DisplayName("每个发信 reasonType 都有 ReasonType 与通知模板声明")
    void everyMailReasonHasDeclarationAndTemplate() throws IOException {
        var declared = names("/extensions/notification.yaml", "ReasonType");

        // 0.0.45 引入申请发码时只加了模板、漏了 ReasonType，生产发信直接失败。
        // 这里把全部发信 reasonType 钉住，防止以后再加邮件时又漏声明。
        var emitted = List.of(
            MemberConstant.ADMIN_MEMBER_SUBMIT,
            MemberConstant.USER_MEMBER_SUBMIT,
            MemberConstant.REVIEW_MEMBER_SUBMIT,
            MemberConstant.REVIEW_MEMBER_REJECT,
            MemberConstant.REVIEW_MEMBER_OFFLINE,
            MemberConstant.USER_MEMBER_WITHDRAW_CODE,
            MemberConstant.ADMIN_MEMBER_WITHDRAW,
            MemberConstant.USER_MEMBER_WITHDRAW_REVIEW,
            MemberConstant.USER_MEMBER_WITHDRAW_RECEIPT,
            MemberConstant.USER_MEMBER_CLAIM_LINK,
            MemberConstant.USER_MEMBER_CLAIM_CODE,
            MemberConstant.USER_MEMBER_APPLY_CODE);
        for (var reason : emitted) {
            assertTrue(declared.contains(reason), reason + " 缺少 ReasonType 声明，邮件将无法投递");
        }

        var templates = resource("/extensions/notification-templates.yaml");
        for (var reason : emitted) {
            assertTrue(templates.contains("reasonType: " + reason),
                reason + " 缺少通知模板声明");
        }
    }
}
