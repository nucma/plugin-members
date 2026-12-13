package run.halo.members.service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * 联网检索：给「覆盖在校生」找可引用的公开来源。
 *
 * <p>只用公开搜索结果页，不需要 API Key。搜狗中文结果最稳，放第一顺位；
 * QQ 元宝与百度作为兜底（前者多为脚本渲染、后者常弹安全验证，抓不到就跳过，
 * 不会把空结果当成「学校没有学生」）。</p>
 *
 * <p>凡是抓取外部页面都做 SSRF 收口：只允许公网 http/https，拒绝私网地址段，
 * 限制响应体积与超时，正文只取纯文本，不执行任何脚本。</p>
 *
 * @since 0.0.52
 */
@Component
@Slf4j
public class WebSearchClient {

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
    private static final int MAX_TEXT = 30_000;
    private static final int MAX_EXCERPT = 2_600;

    private final WebClient client = WebClient.builder()
        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(768 * 1024))
        .build();

    public record Hit(String title, String url, String snippet) {
    }

    /** 依次尝试各引擎，第一个拿到结果的胜出；全部失败返回空列表（调用方转人工）。 */
    public Mono<List<Hit>> search(String query) {
        var q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Mono.just(List.of());
        }
        return searchSogou(q)
            .flatMap(hits -> hits.isEmpty() ? searchBaidu(q) : Mono.just(hits))
            .flatMap(hits -> hits.isEmpty() ? searchQq(q) : Mono.just(hits))
            .doOnError(e -> log.warn("[student-count] 联网检索失败: {}", e.toString()))
            .onErrorReturn(List.of());
    }

    private Mono<List<Hit>> searchSogou(String q) {
        var uri = "https://www.sogou.com/web?query=" + encode(q);
        return get(uri).map(this::parseResults);
    }

    private Mono<List<Hit>> searchBaidu(String q) {
        var uri = "https://www.baidu.com/s?wd=" + encode(q);
        return get(uri).map(this::parseResults);
    }

    private Mono<List<Hit>> searchQq(String q) {
        var uri = "https://so.qq.com/search?query=" + encode(q);
        return get(uri).map(this::parseResults);
    }

    private Mono<String> get(String uri) {
        return client.get()
            .uri(uri)
            .header(HttpHeaders.USER_AGENT, UA)
            .header(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9")
            .retrieve()
            .bodyToMono(String.class)
            .timeout(Duration.ofSeconds(12))
            .onErrorReturn("");
    }

    /** 通用解析：结果页都以 h3 > a 作为标题，紧邻的兄弟节点是摘要。 */
    private List<Hit> parseResults(String html) {
        var hits = new ArrayList<Hit>();
        if (html == null || html.isBlank() || html.contains("安全验证")) {
            return hits;
        }
        var doc = Jsoup.parse(html);
        for (Element h3 : doc.select("h3")) {
            var a = h3.selectFirst("a[href]");
            if (a == null) {
                continue;
            }
            var url = a.attr("abs:href");
            if (!isSafe(url) || url.contains("sogou.com") || url.contains("baidu.com/link")
                || url.contains("so.qq.com")) {
                continue;
            }
            var title = a.text().replaceAll("\\s+", " ").trim();
            var sibling = h3.nextElementSibling();
            var snippet = sibling == null ? "" : sibling.text().replaceAll("\\s+", " ").trim();
            if (snippet.length() < 20) {
                snippet = h3.parent() == null ? "" : h3.parent().text().replaceAll("\\s+", " ").trim();
            }
            if (title.isEmpty() || hits.size() >= 8) {
                continue;
            }
            hits.add(new Hit(title.length() > 160 ? title.substring(0, 160) : title,
                url, snippet.length() > 500 ? snippet.substring(0, 500) : snippet));
        }
        return hits;
    }

    /** 抓正文并截出含在校生关键词的片段；失败返回空串，绝不猜数字。 */
    public Mono<String> fetchExcerpt(String url, String school) {
        if (!isSafe(url)) {
            return Mono.just("");
        }
        return client.get()
            .uri(url)
            .header(HttpHeaders.USER_AGENT, UA)
            .header(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9")
            .retrieve()
            .bodyToMono(String.class)
            .timeout(Duration.ofSeconds(10))
            .map(html -> excerpt(plainText(html), school))
            .onErrorReturn("");
    }

    private String plainText(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        var doc = Jsoup.parse(html);
        doc.select("script,style,nav,footer,header,noscript,svg").remove();
        var text = doc.body() == null ? doc.text() : doc.body().text();
        return text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    }

    private String excerpt(String text, String school) {
        if (text == null || text.isBlank()) {
            return "";
        }
        var keywords = List.of("在校生", "在校学生", "学生人数", "全日制在校", "现有学生", "招生简章");
        var builder = new StringBuilder();
        var used = new ArrayList<Integer>();
        for (String keyword : keywords) {
            int at = text.indexOf(keyword);
            if (at < 0) {
                continue;
            }
            boolean overlap = false;
            for (int start : used) {
                if (Math.abs(start - at) < 320) {
                    overlap = true;
                    break;
                }
            }
            if (overlap) {
                continue;
            }
            used.add(at);
            int from = Math.max(0, at - 220);
            int to = Math.min(text.length(), at + 420);
            builder.append(text, from, to).append('\n');
            if (builder.length() > MAX_EXCERPT) {
                break;
            }
        }
        var result = builder.toString();
        if (result.isEmpty()) {
            // 没有关键词就给开头一段，AI 仍可据此判断「无可用数据」
            return text.substring(0, Math.min(text.length(), 1200));
        }
        return result.length() > MAX_EXCERPT ? result.substring(0, MAX_EXCERPT) : result;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 只放公网地址，挡住 127/10/192.168/172.16-31/169.254 与本地域名。 */
    static boolean isSafe(String url) {
        try {
            var uri = URI.create(url);
            var scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            var host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            var lower = host.toLowerCase(Locale.ROOT);
            if (lower.equals("localhost") || lower.endsWith(".local") || lower.endsWith(".internal")) {
                return false;
            }
            if (isIpv4Literal(lower)) {
                int a = Integer.parseInt(lower.split("\\.")[0]);
                int b = Integer.parseInt(lower.split("\\.")[1]);
                if (a == 10 || a == 127 || a == 0 || (a == 192 && b == 168)
                    || (a == 172 && b >= 16 && b <= 31) || (a == 169 && b == 254)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isIpv4Literal(String host) {
        var parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (char c : part.toCharArray()) {
                if (!Character.isDigit(c)) {
                    return false;
                }
            }
        }
        return true;
    }
}
