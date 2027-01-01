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
