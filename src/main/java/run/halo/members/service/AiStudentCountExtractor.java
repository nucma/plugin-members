package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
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
 * 从「联网检索到的原文片段」里提取在校生数。
 *
 * <p>这是本功能不瞎编的关键：模型只看到Evidence里的真实文字，且只能引用Evidence里出现过的链接；
 * 原文没写数字就必须回 count=null 转人工，不允许凭学校名气或训练记忆给数。
 * 只有原文给了多个下属单位人数时，才允许给「有依据的估算」，并把依据原样写进 basis。</p>
 *
 * @since 0.0.52
 */
@Component
@ConditionalOnClass(name = "run.halo.aifoundation.AiModelService")
@RequiredArgsConstructor
@Slf4j
public class AiStudentCountExtractor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_COUNT = 200_000;
    private static final int MAX_EVIDENCE = 6_500;

    private final ExtensionGetter extensionGetter;

    public record Extraction(Integer count, String sourceTitle, String sourceUrl,
                             String sourceDate, boolean estimated, String basis) {
        public boolean found() {
            return count != null && count > 0;
        }
    }

    /**
     * @param allowedUrls 检索命中的链接白名单，模型不能引用没出现过的 URL
     */
    public Mono<Extraction> extract(String school, String evidence, List<String> allowedUrls) {
        if (school == null || school.isBlank() || evidence == null || evidence.isBlank()) {
            return Mono.just(new Extraction(null, "", "", "", false, ""));
        }
        var request = GenerateTextRequest.builder()
            .system("你是教育数据核验助手。只输出一个 JSON 对象，不要解释、不要 Markdown 代码块。")
            .prompt(buildPrompt(school, evidence))
            .temperature(0.1)
            .maxOutputTokens(900)
            .build();
        var allowed = new HashSet<String>();
        if (allowedUrls != null) {
            for (String url : allowedUrls) {
                if (WebSearchClient.isSafe(url)) {
                    allowed.add(normalizeUrl(url));
                }
            }
        }
        return extensionGetter.getEnabledExtension(AiModelService.class)
            .switchIfEmpty(Mono.error(new IllegalStateException("AI Foundation 未启用")))
            .flatMap(AiModelService::languageModel)
            .flatMap(model -> model.generateText(request))
            .timeout(Duration.ofSeconds(35))
            .map(result -> parse(result.getText(), allowed, evidence))
            .doOnError(error -> log.warn("[student-count] AI 提取失败: {}", error.toString()));
    }

    private String buildPrompt(String school, String evidence) {
        var text = evidence.length() > MAX_EVIDENCE ? evidence.substring(0, MAX_EVIDENCE) : evidence;
        return """
            学校：%s

            以下是从公开网页检索到的原文片段（可能互不相关）：
            ---
            %s
            ---

            只根据上面的原文回答，禁止使用你自己的知识或记忆，禁止编造链接和数字。
            输出格式（只输出 JSON 对象）：
            {"count":整数或null,"sourceTitle":"原文标题","sourceUrl":"原文链接","sourceDate":"原文日期或年份","estimated":false,"basis":""}

            判定规则：
            1. 原文明确写出该校在校生/在校学生人数 → count 填那个整数，estimated=false，basis 留空。
            2. 原文只给出下属学院/年级的人数，可据此汇总 → count 填汇总值，estimated=true，
               basis 用不超过 80 字写明"依据XX学院N人、XX学院M人汇总"，不能只有一句"估算"。
            3. 原文没有可用数字 → count=null，其余字段留空，basis 写"未检索到可引用数据"。
            4. sourceUrl 必须原样取自上面的原文链接，不要改写、不要补路径；没有链接就留空。
            5. count 超过 20 万或小于 1 一律填 null。
            """.formatted(school, text);
    }

    private Extraction parse(String raw, Set<String> allowed) {
        return parse(raw, allowed, "");
    }

    /**
     * 解析模型输出并做证据核验：直接取数要求数字精确出现在检索证据中；
     * 估算（estimated=true）要求依据里列出的每个数字都出现在证据中，且其和等于 count。
     */
    private Extraction parse(String raw, Set<String> allowed, String evidence) {
        if (raw == null || raw.isBlank()) {
            return new Extraction(null, "", "", "", false, "");
        }
        try {
            var cleaned = stripCodeFence(raw);
            JsonNode node = MAPPER.readTree(cleaned);
            Integer count = readCount(node.get("count"));
            if (count == null || count < 1 || count > MAX_COUNT) {
                return new Extraction(null, "", "", "", false, "未检索到可引用数据");
            }
            var url = node.path("sourceUrl").asText("").trim();
            if (!url.isEmpty() && !allowed.contains(normalizeUrl(url))) {
                // 模型自己编的链接：整条不采信，宁可转人工
                return new Extraction(null, "", "", "", false, "来源链接不在检索结果中");
            }
            boolean estimated = node.path("estimated").asBoolean(false);
            var basis = node.path("basis").asText("").trim();
            if (estimated && basis.length() < 8) {
                return new Extraction(null, "", "", "", false, "估算缺少依据");
            }
            var evidenceCheck = verifyAgainstEvidence(count, estimated, basis,
                evidence == null ? "" : evidence);
            if (evidenceCheck != null) {
                return new Extraction(null, "", "", "", false, evidenceCheck);
            }
            var title = node.path("sourceTitle").asText("").trim();
            var date = node.path("sourceDate").asText("").trim();
            return new Extraction(count,
                title.length() > 160 ? title.substring(0, 160) : title,
                url,
                date.length() > 40 ? date.substring(0, 40) : date,
                estimated,
                basis.length() > 200 ? basis.substring(0, 200) : basis);
        } catch (Exception e) {
            log.warn("[student-count] AI 返回无法解析: {}", e.getMessage());
            return new Extraction(null, "", "", "", false, "AI 返回格式错误");
        }
    }

    /**
     * 数字核验：返回 null 表示通过，否则返回拒绝原因。
     */
    static String verifyAgainstEvidence(int count, boolean estimated, String basis, String evidence) {
        if (evidence == null || evidence.isBlank()) {
            return "缺少检索证据，数字不予采信";
        }
        var normalizedEvidence = normalizeDigits(evidence);
        if (!estimated) {
            return containsWholeNumber(normalizedEvidence, count)
                ? null : "数字未在检索证据中出现";
        }
        if (basis == null || basis.isBlank()) {
            return "估算缺少依据";
        }
        var numbers = new java.util.ArrayList<Long>();
        var matcher = java.util.regex.Pattern.compile("(\\d{1,3}(?:,\\d{3})+|\\d{1,6})")
            .matcher(normalizeDigits(basis));
        while (matcher.find()) {
            try {
                numbers.add(Long.parseLong(matcher.group(1).replace(",", "")));
            } catch (NumberFormatException ignored) {
                // skip
            }
        }
        if (numbers.isEmpty()) {
            return "估算依据中未列出可核对的数字";
        }
        long sum = 0;
        for (var number : numbers) {
            if (!containsWholeNumber(normalizedEvidence, number)) {
                return "估算依据中的数字未在证据中出现: " + number;
            }
            sum += number;
        }
        if (sum != count) {
            return "估算汇总值与依据数字之和不一致";
        }
        return null;
    }

    /** 整数匹配：前后不能再是数字，避免 "123" 命中 "1234" 的子串（HALO-056）。 */
    private static boolean containsWholeNumber(String text, long number) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return java.util.regex.Pattern
            .compile("(?<![0-9])" + java.util.regex.Pattern.quote(String.valueOf(number)) + "(?![0-9])")
            .matcher(text)
            .find();
    }

    /** 去掉数字之间的千分位逗号/空格，便于做「数字是否出现」的精确匹配。 */
    private static String normalizeDigits(String text) {
        return text == null ? "" : text.replaceAll("(?<=\\d)[,，\\s](?=\\d)", "");
    }

    private static String stripCodeFence(String raw) {
        var text = raw.trim();
        if (text.startsWith("```")) {
            int first = text.indexOf('\n');
            if (first > 0) {
                text = text.substring(first + 1);
            }
            int last = text.lastIndexOf("```");
            if (last > 0) {
                text = text.substring(0, last);
            }
        }
        return text.trim();
    }

    private static Integer readCount(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.canConvertToInt()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            String digits = node.asText().replaceAll("[,，\\s]", "");
            if (digits.matches("\\d{1,6}")) {
                return Integer.parseInt(digits);
            }
        }
        return null;
    }

    private static String normalizeUrl(String url) {
        return url.trim().replaceAll("^https?://", "").replaceAll("[/\\s]+$", "").toLowerCase();
    }
}
