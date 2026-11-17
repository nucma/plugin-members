package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/**
 * 基于 AI Foundation 默认语言模型的学校关联分析实现。
 *
 * <p>仅在类路径存在 AI Foundation SDK 时注册，避免站点未安装该插件时出现类加载失败。</p>
 *
 * <p>提示词与解析严格对齐《成员关系网-关系规范》：模型只能输出后台勾选维度所允许的关系键，
 * 并按规范 §四 给出完整字段；解析端认不出的关系键<b>直接丢弃</b>。早先版本会把非法 category
 * 兜底成「第一个已启用维度」，等于让模型的幻觉拿到一条可连线的边，这条口子已经封掉。</p>
 *
 * @since 1.15.0
 */
@Component
@ConditionalOnClass(name = "run.halo.aifoundation.AiModelService")
@RequiredArgsConstructor
@Slf4j
public class AiSchoolAffinityService implements SchoolAffinityService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_SCHOOLS = 40;

    private final ExtensionGetter extensionGetter;

    @Override
    public Mono<List<AffinityLink>> analyze(List<String> schools, AffinityOptions options) {
        if (schools == null || schools.size() < 2) {
            return Mono.just(List.of());
        }
        var effective = options == null ? AffinityOptions.defaults() : options;
        var limited = schools.size() > MAX_SCHOOLS ? schools.subList(0, MAX_SCHOOLS) : schools;
        var allowed = allowedRelations(effective.aspects());
        if (allowed.isEmpty()) {
            return Mono.just(List.of());
        }
        var request = GenerateTextRequest.builder()
            .system("你是教育数据分析助手，只输出 JSON，不要输出解释或 Markdown 代码块。")
            .prompt(buildPrompt(limited, effective, allowed))
            .temperature(0.2)
            .maxOutputTokens(2000)
            .build();
        return extensionGetter.getEnabledExtension(AiModelService.class)
            .switchIfEmpty(Mono.error(new IllegalStateException("AI Foundation 未启用")))
            .flatMap(AiModelService::languageModel)
            .flatMap(model -> model.generateText(request))
            // N15：模型调用必须有上限，否则一次 AI 卡死就占用端点线程并拖垮前端等待
            .timeout(Duration.ofSeconds(30))
            .map(result -> parse(result.getText(), limited, effective, allowed))
            // 失败必须往外抛：若在这里吞成空列表，调用方会当成「分析成功、确实没有关联」
            // 并把空结果落盘，此后每个访客拿到的都是「零连线」，要等成员集合再变才会重算。
            .doOnError(error -> log.warn("学校关联分析失败：{}", error.getMessage()));
    }

    /**
     * 后台勾选的维度 → 允许模型输出的关系键。
     *
     * <p>规范 §一 把「同城 / 同省 / 同圈层 / 同主管」划成背景层（不画线），这里直接剔除：
     * 模型没有输出它们的权限，就不可能产出一条本该只是标签的连线。</p>
     */
    static Set<Relation> allowedRelations(Set<String> aspects) {
        var allowed = EnumSet.noneOf(Relation.class);
        var all = aspects == null || aspects.isEmpty();
        if (all || aspects.contains("cooperation")) {
            allowed.add(Relation.COOPERATION);
        }
        if (all || aspects.contains("region")) {
            allowed.add(Relation.SAME_SCHOOL);
            allowed.add(Relation.SAME_DISTRICT);
        }
        if (all || aspects.contains("organization")) {
            allowed.add(Relation.GROUP_SCHOOL);
            allowed.add(Relation.CLOUD_CLASS);
            allowed.add(Relation.TRUSTEESHIP);
            allowed.add(Relation.ORGANIZATION);
        }
        allowed.removeIf(relation -> !relation.drawable());
        return allowed;
    }

    private String buildPrompt(List<String> schools, AffinityOptions options,
                               Set<Relation> allowed) {
        var builder = new StringBuilder();
        builder.append("以下是成员所属的学校列表：\n");
        for (int i = 0; i < schools.size(); i++) {
            builder.append(i + 1).append(". ").append(schools.get(i)).append('\n');
        }
        var geo = options.geo();
        if (!geo.isEmpty()) {
            builder.append("\n学校字典（后台已核实，直接采信，不要自己猜省市区县）：\n");
            for (String school : schools) {
                var parts = geo.get(school);
                if (parts == null || parts.length == 0) {
                    continue;
                }
                builder.append("- ").append(school).append("：").append(String.join(" / ", parts))
                    .append('\n');
            }
        }
        builder.append("\n请判断这些学校之间是否存在下列关系（只允许使用这些 category）：\n");
        for (Relation relation : allowed) {
            builder.append("- ").append(relation.key()).append("：").append(describe(relation))
                .append('\n');
        }
        builder.append("""

            判定口径：
            1. 只在有明确依据时连线；凭印象的「可能有关」不要输出。
            2. 同一对学校只输出一条，取层级最高、最强那条。group-school / cloud-class / trusteeship
               是有向关系，a 写主办校（输出集团 / 云校的一方），b 写承办校。
            3. 行政区划、集团归属、主管单位以「学校字典」为准，字典里没有的学校不参与地缘判断。
            4. strength 表示关系强度，低于 0.35 的不要输出。
            5. confidence 表示你对这条结论的把握：有一手来源给 0.7 以上，只有二手报道给 0.5~0.7，
               不确定给 0.5 以下。
            6. evidence 只填真实存在、可访问的链接；没有链接就给空数组，不要编造 URL。

            只输出 JSON 数组，不要任何解释或代码块标记。数组元素格式：
            {"a":"学校名称","b":"学校名称","strength":0.8,"category":"group-school",
            "reason":"不超过 40 字的中文依据","points":["同区县","同圈层"],
            "evidence":[{"title":"来源标题","url":"https://...","date":"2025-09-01"}],
            "confidence":0.8}

            要求：
            - a、b 必须来自上面的学校列表，且不能相同
            - category 必须是上面列出的键之一
            - points 为共同点标签，最多 3 条、每条不超过 12 字
            - 无法判断存在关联的学校对不要输出
            """);
        builder.append("- 最多输出 ").append(options.maxLinks())
            .append(" 条，按重要性从高到低排\n");
        return builder.toString();
    }

    private static String describe(Relation relation) {
        return switch (relation) {
            case GROUP_SCHOOL -> "集团校 / 成员校关系（a 是主办校，b 是成员校）";
            case CLOUD_CLASS -> "云校班：a 校向 b 校输出班级或课程";
            case TRUSTEESHIP -> "委托管理：a 校托管 b 校";
            case SAME_SCHOOL -> "同一所学校（含同一校区的不同名字）";
            case SAME_DISTRICT -> "同一区县的两所学校";
            case COOPERATION -> "合作：联合办学、共建项目、学术或赛事合作";
            case ORGANIZATION -> "共同的小组织：联盟、协会、社团、校友会等";
            default -> relation.key();
        };
    }

    /** 包内可见：口径（丢什么、留什么）是规范的一部分，单测要能直接喂模型原文。 */
    static List<AffinityLink> parse(String text, List<String> allowedSchools,
                                    AffinityOptions options, Set<Relation> allowed) {
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("模型返回为空");
        }
        try {
            var root = readArray(text);
            var allowedSet = new HashSet<>(allowedSchools);
            var links = new ArrayList<AffinityLink>();
            for (JsonNode item : root) {
                var a = item.path("a").asText("").trim();
                var b = item.path("b").asText("").trim();
                if (a.isEmpty() || b.isEmpty() || a.equals(b)) {
                    continue;
                }
                if (!allowedSet.contains(a) || !allowedSet.contains(b)) {
                    continue;
                }
                var relation = Relation.fromKey(item.path("category").asText(""));
                // 认不出、或后台没勾这个维度：丢掉。不允许兜底成别的类型。
                if (relation == null || !allowed.contains(relation)) {
                    continue;
                }
                var strength = clamp(item.path("strength").asDouble(0));
                if (strength < MIN_STRENGTH) {
                    continue;
                }
                var evidence = readEvidence(item.path("evidence"));
                links.add(new AffinityLink(a, b, strength, relation.layer(), relation.key(),
                    relation.directed() ? a + " -> " + b : null,
                    truncate(item.path("reason").asText("").trim(), 40),
                    readPoints(item.path("points")), evidence,
                    clamp(item.path("confidence").asDouble(0.5)),
                    // 规范 §三 红线：结构层只认人工核实的字典，模型说的结构关系一律算「疑似」。
                    relation.priority() != 1 && hasUrl(evidence)));
            }
            var deduped = SchoolAffinityService.dedupeByPairPriority(links);
            return deduped.size() > options.maxLinks()
                ? deduped.subList(0, options.maxLinks())
                : deduped;
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("解析学校关联结果失败：" + error.getMessage(), error);
        }
    }

    /** 模型既可能直接回数组，也可能裹一层 {"links":[…]}，两种都收。 */
    private static JsonNode readArray(String text) throws Exception {
        JsonNode root;
        if (text.trim().startsWith("{")) {
            root = MAPPER.readTree(text.trim()).path("links");
        } else {
            var start = text.indexOf('[');
            var end = text.lastIndexOf(']');
            if (start < 0 || end <= start) {
                throw new IllegalStateException("模型未返回 JSON 数组");
            }
            root = MAPPER.readTree(text.substring(start, end + 1));
        }
        if (!root.isArray()) {
            throw new IllegalStateException("模型返回的 JSON 不是数组");
        }
        return root;
    }

    private static List<AffinityLink.Evidence> readEvidence(JsonNode node) {
        if (!node.isArray()) {
            return List.of();
        }
        var seen = new LinkedHashSet<String>();
        var list = new ArrayList<AffinityLink.Evidence>();
        for (JsonNode item : node) {
            var title = truncate(item.path("title").asText("").trim(), 40);
            var url = httpUrl(item.path("url").asText("").trim());
            if (title.isEmpty() && url.isEmpty()) {
                continue;
            }
            if (seen.add(url + "|" + title) && list.size() < 3) {
                list.add(new AffinityLink.Evidence(title, url, item.path("date").asText("").trim()));
            }
        }
        return list;
    }

    private static List<String> readPoints(JsonNode node) {
        if (!node.isArray()) {
            return List.of();
        }
        var seen = new LinkedHashSet<String>();
        for (JsonNode item : node) {
            var point = truncate(item.asText("").trim(), 12);
            if (!point.isEmpty()) {
                seen.add(point);
            }
            if (seen.size() >= 3) {
                break;
            }
        }
        return List.copyOf(seen);
    }

    /** 只接受 http/https 绝对地址：相对路径、javascript: 之类一律当没有链接。 */
    static String httpUrl(String value) {
        if (value == null) {
            return "";
        }
        var url = value.trim();
        var lower = url.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://") ? url : "";
    }

    private static boolean hasUrl(List<AffinityLink.Evidence> evidence) {
        return evidence.stream().anyMatch(item -> !item.url().isEmpty());
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
