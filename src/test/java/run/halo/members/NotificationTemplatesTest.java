package run.halo.members;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 通知模板快照契约（HALO-078）：ReasonType 与 NotificationTemplate 一一对应、
 * 不再内嵌 base64 品牌图、品牌图可替换可关闭、声明的属性与模板变量对齐。
 */
class NotificationTemplatesTest {

    private static String resource(String name) throws IOException {
        try (var stream = NotificationTemplatesTest.class.getClassLoader()
            .getResourceAsStream("extensions/" + name)) {
            assertThat(stream).as("resource %s", name).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("每个 ReasonType 都有对应模板，且品牌图可配置可关闭")
    void templatesMatchReasonTypesAndUseConfigurableBrandLogo() throws Exception {
        String reasons = resource("notification.yaml");
        String templates = resource("notification-templates.yaml");

        Map<String, List<String>> propertiesByReason = new HashMap<>();
        String currentReason = null;
        Set<String> declaredReasons = new HashSet<>();
        for (String line : reasons.split("\r?\n")) {
            if (line.startsWith("kind: ReasonType")) {
                currentReason = null;
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.startsWith("name: ") && currentReason == null
                && !trimmed.startsWith("name: template-")) {
                currentReason = trimmed.substring("name: ".length()).trim();
                declaredReasons.add(currentReason);
                propertiesByReason.put(currentReason, new ArrayList<>());
            } else if (currentReason != null && trimmed.startsWith("- name: ")) {
                propertiesByReason.get(currentReason)
                    .add(trimmed.substring("- name: ".length()).trim());
            }
        }
        assertThat(declaredReasons).isNotEmpty();

        Set<String> templatedReasons = new HashSet<>();
        String currentTemplate = null;
        StringBuilder currentBody = new StringBuilder();
        for (String line : templates.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.equals("kind: NotificationTemplate")) {
                if (currentTemplate != null) {
                    assertTemplate(currentTemplate, currentBody.toString(), propertiesByReason);
                }
                currentTemplate = null;
                currentBody.setLength(0);
            } else if (trimmed.startsWith("reasonType: ")) {
                currentTemplate = trimmed.substring("reasonType: ".length()).trim();
                templatedReasons.add(currentTemplate);
            }
            currentBody.append(line).append('\n');
        }
        if (currentTemplate != null) {
            assertTemplate(currentTemplate, currentBody.toString(), propertiesByReason);
        }

        assertThat(templatedReasons).containsAll(declaredReasons);
        assertThat(templates)
            .doesNotContain("data:image")
            .doesNotContain("nucma.cn");
    }

    @Test
    @DisplayName("模板渲染快照：任一模板表达式变更即报警（HALO-078）")
    void renderingSnapshot() throws Exception {
        String templates = resource("notification-templates.yaml");
        Map<String, Object> vars = new HashMap<>();
        vars.put("autoApproved", false);
        vars.put("reviewResult", "APPROVED");
        vars.put("rejectReason", "资料不符");
        vars.put("approveUrl", "https://example.test/approve");
        vars.put("rejectUrl", "https://example.test/reject");
        vars.put("displayName", "测试成员");
        vars.put("school", "清华大学");
        vars.put("qq", "12345678");
        vars.put("email", "12345678@qq.com");
        vars.put("groupName", "核心成员");
        vars.put("reviewUrl", "/console/members");
        vars.put("brandName", "NUCMA");
        vars.put("brandDomain", "example.test");
        vars.put("brandLogoUrl", "https://example.test/logo.png");
        vars.put("code", "123456");
        vars.put("claimButtonHtml", "<a href=\"https://example.test/claim\">认领</a>");
        vars.put("adminUsername", "admin");
        vars.put("adminEmail", "admin@example.test");
        vars.put("memberName", "member-1");
        vars.put("reason", "测试原因");
        var digests = new java.util.LinkedHashMap<String, String>();
        String current = null;
        StringBuilder body = new StringBuilder();
        for (String line : templates.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.equals("kind: NotificationTemplate")) {
                if (current != null) {
                    digests.put(current, sha256(body.toString()));
                }
                current = null;
                body.setLength(0);
            } else if (trimmed.startsWith("reasonType: ")) {
                current = trimmed.substring("reasonType: ".length()).trim();
            }
            if (current != null) {
                body.append(run.halo.members.service.MemberDirectMailService.render(line, vars))
                    .append('\n');
            }
        }
        if (current != null) {
            digests.put(current, sha256(body.toString()));
        }
        assertThat(digests).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
            Map.entry("admin-member-submit",
                "d862ed154394db178a9e061d6f8d2808ae64fcd7f2f82df3dc986caec1f82790"),
            Map.entry("user-member-withdraw-code",
                "2f2f6080b37703c98b1840ada677b8fbb0f59ae3869259974a734f7cb88a3bfb"),
            Map.entry("user-member-apply-code",
                "c0054f46b0ea6a875a1ed6047fa2bd36f483a888575cb438003eca5cb10209e6"),
            Map.entry("user-member-submit",
                "231af451b48641a2d0a5fe0c861e1ee4bace74bb18bba1d0c1b54b35350203a5"),
            Map.entry("review-member-submit",
                "02471fee7c88f032e97cb310a73774c49d1ce0f0f354d5fcdd3bb24027b5dce3"),
            Map.entry("review-member-reject",
                "4ac170ff906cdd734fb36a8fc3ad0cff69580c14f08cd6a368efb047c13798c0"),
            Map.entry("review-member-offline",
                "a4e666f88340e81cf866f24424bc5cdec5229e5ffebd59b488a6912a1e16cafe"),
            Map.entry("admin-member-withdraw",
                "ca1fbb13db5a9eba9b732de69fb542bda967764a870328bb3a127914947ff41d"),
            Map.entry("user-member-withdraw-review",
                "596ba75f490c3dc00f09ac77e1fa6117a028d8f79f848a826a547f9a801b66d5"),
            Map.entry("user-member-withdraw-receipt",
                "ac10f42583988d98a8768a89cfb8b8adf589109591bc5f719dab029065ef1bd1"),
            Map.entry("user-member-claim-link",
                "dc0c8708480362bf5cab5534627c08c9c65b4a42258e6f12f97c2f52b545b952"),
            Map.entry("user-member-claim-code",
                "0e433478cb51ba9bd519465062eb4fd8b7d77337d99e3b4fdb0be4ec8b810f18"),
            Map.entry("admin-member-claim-profile",
                "294e9b092f4f40380a4b91002c475b2061c2089586e7b3eeea76a0055161135d")));
    }

    private static String sha256(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static void assertTemplate(String reasonType, String body,
        Map<String, List<String>> propertiesByReason) {
        if (body.contains("htmlBody:")) {
            assertThat(body)
                .as("html template for %s", reasonType)
                .contains("brandName", "brandDomain", "brandLogoUrl",
                    "th:if=\"${brandLogoUrl != null and brandLogoUrl != ''}\"");
        }
        // 模板渲染用到的变量必须在 ReasonType 里声明，防拼写错误导致运行时空值
        var declared = new HashSet<>(propertiesByReason.getOrDefault(reasonType, List.of()));
        var matcher = java.util.regex.Pattern.compile("\\[\\(\\$\\{([a-zA-Z][a-zA-Z0-9_]*)");
        var found = matcher.matcher(body);
        while (found.find()) {
            assertThat(declared)
                .as("variable %s used by template of %s", found.group(1), reasonType)
                .contains(found.group(1));
        }
    }
}
