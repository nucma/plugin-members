package run.halo.members.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;
import run.halo.members.service.SchoolDictService.Entry;

/**
 * 用 AI Foundation 默认模型补全学校字典（省 / 市 / 区县 / 学段 / 性质 / 主管 / 圈层 / 集团归属）。
 *
 * <p>产出统一标 {@code source=ai}、{@code verified=false}：模型说的行政区划可以用来看，
 * 但规范 §三 规定「结构层（集团校 / 云校班 / 托管）只有人工核实过才允许画实线」，
 * 所以这类条目在前台只会得到「疑似」标签。管理员核对后把 ConfigMap 里的
 * {@code source} 改成 {@code manual}（或删除该条让下次重新补全），实线才会出现。</p>
 *
 * @since 0.0.36
 */
@Component
@ConditionalOnClass(name = "run.halo.aifoundation.AiModelService")
@RequiredArgsConstructor
@Slf4j
public class AiSchoolDictService implements SchoolDictService {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** 一轮最多补这么多所：批量导入成员时也不会一次塞给模型上百个校名 */
    private static final int MAX_PER_ROUND = 12;

    private final ExtensionGetter extensionGetter;

    @Override
    public Mono<List<Entry>> complete(List<String> names) {
        if (names == null || names.isEmpty()) {
            return Mono.just(List.of());
        }
        var limited = names.size() > MAX_PER_ROUND ? names.subList(0, MAX_PER_ROUND) : names;
        var request = GenerateTextRequest.builder()
            .system("你是中国基础教育学校档案助手，只输出 JSON，不要输出解释或 Markdown 代码块。")
            .prompt(buildPrompt(limited))
            .temperature(0.1)
            .maxOutputTokens(1800)
            .build();
        return extensionGetter.getEnabledExtension(AiModelService.class)
            .switchIfEmpty(Mono.error(new IllegalStateException("AI Foundation 未启用")))
            .flatMap(AiModelService::languageModel)
            .flatMap(model -> model.generateText(request))
            .timeout(Duration.ofSeconds(45))
            .map(result -> parse(result.getText(), limited))
            .doOnError(error -> log.warn("[school-dict] 字典补全失败：{}", error.getMessage()));
    }

    private static String buildPrompt(List<String> names) {
        var builder = new StringBuilder();
        builder.append("请给出下列学校的档案信息：\n");
        for (int i = 0; i < names.size(); i++) {
            builder.append(i + 1).append(". ").append(names.get(i)).append('\n');
        }
        builder.append("""

            只输出 JSON 数组，不要任何解释或代码块标记。数组元素格式：
            {"name":"规范校名","alias":["常用简称"],
            "province":"省或直辖市","city":"地级市","district":"区县",
            "stage":"高中|初中|完中|九年一贯制|小学","type":"公办|民办",
            "authority":"主管部门，如 市教委直属 / XX区教委",
            "circles":["圈层，如 七龙珠、市重点"],
            "src":"依据标题","srcUrl":"https:// 可访问的链接",
            "group":{"host":"主办校规范名","kind":"group-school","since":"2021"},
            "operator":{"host":"本校作为主办校输出的对象校规范名","kind":"cloud-class","since":"2019"}}

            要求：
            - name 必须是「规范校名（全称）」，且与上面列表中的学校是同所学校；上面列表写的是简称时，name 填规范全称
            - 不确定的字段填空字符串，group / operator 不存在时填 null，不要为了填满而编造
            - srcUrl 只填真实存在的官网 / 政府公开文件 / 官方公众号链接，没有就给空字符串
            - district 必须写全（含「区 / 县」后缀），拿不准就留空
            - kind 只能是 group-school / cloud-class / trusteeship 三者之一
            - 完全无法确认是哪所学校时，不要输出这一条
            """);
        return builder.toString();
    }

    private List<Entry> parse(String text, List<String> requested) {
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("模型返回为空");
        }
        var start = text.indexOf('[');
        var end = text.lastIndexOf(']');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("模型未返回 JSON 数组");
        }
        try {
            JsonNode root = MAPPER.readTree(text.substring(start, end + 1));
            if (!root.isArray()) {
                throw new IllegalStateException("模型返回的 JSON 不是数组");
            }
            var wanted = new ArrayList<String>();
            requested.forEach(name -> wanted.add(SchoolDictStore.normalize(name)));
            var out = new ArrayList<Entry>();
            for (JsonNode item : root) {
                var name = item.path("name").asText("").trim();
                // 模型可能把简称改写成了全称，也可能凭空多出一所。只收「和请求同源」的条目：
                // 要么规范化后就是请求的那条，要么请求名出现在它的别名里。
                if (name.isEmpty() || !matchesRequest(item, name, wanted)) {
                    continue;
                }
                var kind = relationKind(item.path("group"));
                var operatorKind = relationKind(item.path("operator"));
                out.add(new Entry(name, readStrings(item.path("alias")),
                    text2(item, "province"), text2(item, "city"), text2(item, "district"),
                    text2(item, "stage"), text2(item, "type"), text2(item, "authority"),
                    readStrings(item.path("circles")), text2(item, "src"),
                    httpUrl(text2(item, "srcUrl")), kind, operatorKind, "ai", false));
            }
            return out;
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("解析学校字典失败：" + error.getMessage(), error);
        }
    }

    private static boolean matchesRequest(JsonNode item, String name, List<String> wanted) {
        if (wanted.contains(SchoolDictStore.normalize(name))) {
            return true;
        }
        for (JsonNode alias : item.path("alias")) {
            if (wanted.contains(SchoolDictStore.normalize(alias.asText("")))) {
                return true;
            }
        }
        return false;
    }

    private static Entry.Rel relationKind(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            return null;
        }
        var host = node.path("host").asText("").trim();
        if (host.isEmpty()) {
            return null;
        }
        var kind = node.path("kind").asText("group-school").trim();
        if (!List.of("group-school", "cloud-class", "trusteeship").contains(kind)) {
            kind = "group-school";
        }
        return new Entry.Rel(host, kind, node.path("since").asText("").trim());
    }

    private static List<String> readStrings(JsonNode node) {
        if (!node.isArray()) {
            return List.of();
        }
        var out = new ArrayList<String>();
        for (JsonNode item : node) {
            var value = item.asText("").trim();
            if (!value.isEmpty() && !out.contains(value) && out.size() < 8) {
                out.add(value);
            }
        }
        return out;
    }

    private static String text2(JsonNode node, String field) {
        return node.path(field).asText("").trim();
    }

    /** 只接受 http/https 绝对地址，其余（包括模型编出的相对路径）一律丢掉。 */
    static String httpUrl(String value) {
        if (value == null) {
            return "";
        }
        var url = value.trim();
        var lower = url.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://") ? url : "";
    }

    /** 给单测与回落路径用：把 JSON 直接读成条目列表。 */
    static List<Entry> readEntries(String json) throws Exception {
        return MAPPER.readValue(json, new TypeReference<>() {
        });
    }
}
