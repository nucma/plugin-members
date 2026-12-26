package run.halo.members.service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * 联网检索：给「覆盖在校生」找可引用的公开来源。
 *
 * <p>国内服务器机房 IP 实测（2026-12-26）：搜狗桌面/移动均跳验证码；Bing 返回无关缓存页；
 * 360 搜索 {@code data-mdurl} 直接给真实目标 URL，最稳定；百度桌面结果可用 302 Location 解析出真实 URL。</p>
 *
 * <p>安全与容量约束：只允许公网 http/https；不跟随重定向解析跳转（仅取首跳 Location 再校验）；
 * 限制响应字节数与单步超时；正文只取纯文本，不执行任何脚本。</p>
 */
@Component
public class WebSearchClient {

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final int MAX_TEXT = 30_000;
    private static final int MAX_EXCERPT = 2_600;
    private static final int MAX_HITS = 8;
    private static final Pattern CHARSET_PATTERN =
        Pattern.compile("charset=[\"']?([a-zA-Z0-9_-]+)", Pattern.CASE_INSENSITIVE);

    private final WebClient htmlClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(
            HttpClient.create().followRedirect(true).responseTimeout(Duration.ofSeconds(8))))
        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(1536 * 1024))
        .build();

    private final WebClient redirectClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(
            HttpClient.create().followRedirect(false).responseTimeout(Duration.ofSeconds(5))))
        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(256 * 1024))
        .build();

    public record Hit(String title, String url, String snippet) {
    }

    /** 依次尝试可用渠道（360 优先，百度 302 解析补充），合并去重并按与学校关键词的相关度排序。 */
    public Mono<List<Hit>> search(String query) {
        var q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Mono.just(List.of());
        }
        String schoolHint = q.split("\\s+")[0];
        return searchSo360(q)
            .flatMap(first -> {
                if (first.size() >= 4) {
                    return Mono.just(first);
                }
                return searchBaiduResolved(q)
                    .map(second -> mergeHits(first, second))
                    .onErrorReturn(first);
            })
            .map(hits -> sortByRelevance(hits, schoolHint))
            .map(hits -> hits.size() > MAX_HITS ? hits.subList(0, MAX_HITS) : hits)
            .onErrorReturn(List.of());
    }

    private Mono<List<Hit>> searchSo360(String q) {
        var uri = "https://www.so.com/s?q=" + encode(q);
        return get(uri)
            .map(this::parseSo360)
            .onErrorReturn(List.of());
    }

    private Mono<List<Hit>> searchBaiduResolved(String q) {
        var uri = "https://www.baidu.com/s?wd=" + encode(q);
        return get(uri)
            .map(this::parseBaiduCandidates)
            .flatMap(candidates -> Flux.fromIterable(candidates.stream().limit(6).toList())
                .flatMap(this::resolveBaiduCandidate, 4)
                .collectList())
            .map(list -> list.stream()
                .filter(h -> !h.url().isBlank() && isSafe(h.url()) && !isJunkUrl(h.url()))
                .toList())
            .onErrorReturn(List.of());
    }

    private Mono<Hit> resolveBaiduCandidate(Hit candidate) {
        if (!candidate.url().contains("baidu.com/link")) {
            return Mono.just(candidate);
        }
        return browserHeaders(redirectClient.method(HttpMethod.GET)
            .uri(URI.create(candidate.url())))
            .exchangeToMono(resp -> {
                String location = resp.headers().asHttpHeaders().getFirst("Location");
                if (location != null && !location.isBlank()) {
                    return resp.releaseBody().thenReturn(location.trim());
                }
                return resp.bodyToMono(byte[].class)
                    .defaultIfEmpty(new byte[0])
                    .map(bytes -> extractJsRedirect(new String(bytes, StandardCharsets.UTF_8)));
            })
            .timeout(Duration.ofSeconds(5))
            .onErrorReturn("")
            .flatMap(location -> location == null || location.isBlank()
                ? Mono.<Hit>empty()
                : Mono.just(new Hit(candidate.title(), location.trim(), candidate.snippet())));
    }

    static String extractJsRedirect(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String sample = body.length() > 8192 ? body.substring(0, 8192) : body;
        var m = Pattern.compile("URL=([^'\"\\s>]+)|window\\.location(?:\\.replace\\(|\\.href\\s*=)?\\s*\\(?['\"]([^'\"]+)['\"]")
            .matcher(sample);
        if (m.find()) {
            String target = m.group(1) != null ? m.group(1) : m.group(2);
            return target == null ? "" : target.trim();
        }
        return "";
    }

    private static WebClient.RequestHeadersSpec<?> browserHeaders(WebClient.RequestHeadersSpec<?> spec) {
        return spec.header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")
            .header("sec-ch-ua", "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not-A.Brand\";v=\"99\"")
            .header("sec-ch-ua-mobile", "?0")
            .header("sec-ch-ua-platform", "\"Windows\"");
    }

    static List<Hit> mergeHits(List<Hit> first, List<Hit> second) {
        Map<String, Hit> byUrl = new LinkedHashMap<>();
        for (Hit h : first) {
            byUrl.putIfAbsent(h.url(), h);
        }
        for (Hit h : second) {
            byUrl.putIfAbsent(h.url(), h);
        }
        return new ArrayList<>(byUrl.values());
    }

    /** 360 搜索结果：a/h3 上的 data-mdurl 就是目标真实 URL（无需解跳转）。包内可见供单测调用。 */
    List<Hit> parseSo360(String html) {
        var hits = new ArrayList<Hit>();
        if (html == null || html.isBlank()) {
            return hits;
        }
        var doc = Jsoup.parse(html, "https://www.so.com/");
        var seen = new java.util.HashSet<String>();
        for (Element h3 : doc.select("h3")) {
            Element anchor = h3.selectFirst("a[data-mdurl]");
            String url = "";
            if (anchor != null) {
                url = anchor.attr("data-mdurl").trim();
            } else if (h3.hasAttr("data-mdurl")) {
                url = h3.attr("data-mdurl").trim();
            }
            if (url.isEmpty()) {
                continue;
            }
            String title = (anchor != null ? anchor.text() : h3.text()).replaceAll("\\s+", " ").trim();
            String snippet = containerSnippet(h3, title);
            addIfValid(hits, seen, title, url, snippet);
            if (hits.size() >= 10) {
                break;
            }
        }
        return hits;
    }

    /** 百度候选结果：先保留 baidu.com/link 跳转地址，随后由 resolveBaiduCandidate 取 Location。包内可见供单测。 */
    List<Hit> parseBaiduCandidates(String html) {
        var hits = new ArrayList<Hit>();
        if (html == null || html.isBlank() || html.contains("百度安全验证")) {
            return hits;
        }
        var doc = Jsoup.parse(html, "https://www.baidu.com/");
        var seen = new java.util.HashSet<String>();
        for (Element h3 : doc.select("h3")) {
            Element a = h3.selectFirst("a[href]");
            if (a == null) {
                continue;
            }
            String url = ancestorMu(h3);
            if (url.isBlank()) {
                url = a.attr("abs:href");
                if (url.isBlank()) {
                    url = a.attr("href").trim();
                }
            }
            String title = a.text().replaceAll("\\s+", " ").trim();
            String snippet = containerSnippet(h3, title);
            addIfValid(hits, seen, title, url, snippet);
            if (hits.size() >= 8) {
                break;
            }
        }
        return hits;
    }

    /** 百度结果容器常直接带 mu=真实URL，能省去逐个请求 link?url 解 302。 */
    private static String ancestorMu(Element h3) {
        Element cur = h3;
        for (int i = 0; i < 6 && cur != null; i++) {
            String mu = cur.attr("mu");
            if (mu != null) {
                mu = mu.trim();
                if (mu.startsWith("http://") || mu.startsWith("https://")) {
                    if (!mu.contains("recommend_list.baidu.com") && !mu.contains("nourl.ubs.baidu.com")) {
                        return mu;
                    }
                }
            }
            cur = cur.parent();
        }
        return "";
    }

    private static String containerSnippet(Element h3, String title) {
        Element container = h3;
        for (int i = 0; i < 4 && container.parent() != null; i++) {
            container = container.parent();
            Element copy = container.clone();
            copy.select("script,style,noscript").remove();
            String text = copy.text().replaceAll("\\s+", " ").trim();
            if (text.length() > title.length() + 10 && text.length() < 900) {
                return text;
            }
        }
        return "";
    }

    private static void addIfValid(List<Hit> hits, java.util.Set<String> seen,
                                   String title, String url, String snippet) {
        if (url.isEmpty() || title.isEmpty() || !isSafe(url) || isJunkUrl(url)) {
            return;
        }
        if (!seen.add(url)) {
            return;
        }
        String cleanSnippet = snippet == null ? "" : snippet.replaceAll("\\s+", " ").trim();
        hits.add(new Hit(title.length() > 160 ? title.substring(0, 160) : title,
            url, cleanSnippet.length() > 500 ? cleanSnippet.substring(0, 500) : cleanSnippet));
    }

    /** 排除搜索引擎自身导航/短视频聚合等非正文链接（按域名后缀判断，不误伤普通学校域名）。 */
    static boolean isJunkUrl(String url) {
        try {
            String host = new URI(url).getHost();
            if (host == null) {
                return true;
            }
            String h = host.toLowerCase(Locale.ROOT);
            if (h.equals("bing.com") || h.endsWith(".bing.com")
                || h.equals("so.com") || h.endsWith(".so.com")
                || h.equals("360.com") || h.endsWith(".360.com")
                || h.equals("360.cn") || h.endsWith(".360.cn")
                || h.equals("360kan.com") || h.endsWith(".360kan.com")
                || h.equals("360tres.com") || h.endsWith(".360tres.com")
                || h.equals("sogou.com") || h.endsWith(".sogou.com")
                || h.equals("so.qq.com")
                || h.equals("douyin.com") || h.endsWith(".douyin.com")
                || h.equals("iesdouyin.com") || h.endsWith(".iesdouyin.com")
                || h.equals("kuaishou.com") || h.endsWith(".kuaishou.com")
                || h.equals("bilibili.com") || h.endsWith(".bilibili.com")
                || h.equals("youku.com") || h.endsWith(".youku.com")
                || h.equals("iqiyi.com") || h.endsWith(".iqiyi.com")
                || h.equals("mgtv.com") || h.endsWith(".mgtv.com")
                || h.equals("weibo.com") || h.endsWith(".weibo.com")
                || h.equals("haokan.baidu.com") || h.equals("tieba.baidu.com")
                || h.equals("zhidao.baidu.com")) {
                return true;
            }
            String path = new URI(url).getRawPath();
            return path != null && path.startsWith("/s") && h.contains("baidu.com");
        } catch (Exception e) {
            return true;
        }
    }

    private static List<Hit> sortByRelevance(List<Hit> hits, String schoolHint) {
        var sorted = new ArrayList<>(hits);
        sorted.sort(Comparator.comparingInt(
            (Hit h) -> relevanceScore(h, schoolHint)).reversed());
        return sorted;
    }

    private static int relevanceScore(Hit h, String school) {
        String text = (h.title() + " " + h.snippet()).replaceAll("\\s+", "");
        int score = longestCommonSubstringLength(text, school == null ? "" : school);
        if (h.url().contains(".edu.cn") || h.url().contains(".gov.cn")) {
            score += 3;
        } else if (h.url().contains("baike.baidu.com")) {
            score += 1;
        }
        return score;
    }

    static int longestCommonSubstringLength(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int max = 0;
        int[] dp = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            for (int j = b.length(); j >= 1; j--) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    dp[j] = dp[j - 1] + 1;
                    if (dp[j] > max) {
                        max = dp[j];
                    }
                } else {
                    dp[j] = 0;
                }
            }
        }
        return max;
    }

    private Mono<String> get(String uri) {
        return browserHeaders(htmlClient.get().uri(URI.create(uri)))
            .retrieve()
            .bodyToMono(byte[].class)
            .defaultIfEmpty(new byte[0])
            .timeout(Duration.ofSeconds(8))
            .map(WebSearchClient::decodeHtml)
            .onErrorReturn("");
    }

    /** 按 Content-Type / meta charset 解码（国内大量 gov.cn 老页面仍是 GBK/GB2312）。 */
    static String decodeHtml(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        int probeLen = Math.min(bytes.length, 4096);
        String head = new String(bytes, 0, probeLen, StandardCharsets.ISO_8859_1);
        var m = CHARSET_PATTERN.matcher(head);
        if (m.find()) {
            try {
                return new String(bytes, Charset.forName(m.group(1).trim()));
            } catch (Exception ignored) {
                // fall through to UTF-8
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 抓正文并截出含在校生关键词的片段；失败返回空串，绝不猜数字。 */
    public Mono<String> fetchExcerpt(String url, String school) {
        if (!isSafe(url)) {
            return Mono.just("");
        }
        return browserHeaders(htmlClient.get().uri(URI.create(url)))
            .retrieve()
            .bodyToMono(byte[].class)
            .defaultIfEmpty(new byte[0])
            .timeout(Duration.ofSeconds(8))
            .map(bytes -> excerpt(plainText(decodeHtml(bytes)), school))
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
        var keywords = List.of("在校生", "在校学生", "学生人数", "全日制在校", "现有学生",
            "现有在校生", "学生总数", "办学规模", "招生简章");
        var builder = new StringBuilder();
        var used = new ArrayList<Integer>();
        for (String keyword : keywords) {
            int at = text.indexOf(keyword);
            while (at >= 0 && used.size() < 6) {
                boolean overlap = false;
                for (int start : used) {
                    if (Math.abs(start - at) < 320) {
                        overlap = true;
                        break;
                    }
                }
                if (!overlap) {
                    used.add(at);
                    int from = Math.max(0, at - 220);
                    int to = Math.min(text.length(), at + 420);
                    builder.append(text, from, to).append('\n');
                    break;
                }
                at = text.indexOf(keyword, at + keyword.length());
            }
            if (builder.length() > MAX_EXCERPT) {
                break;
            }
        }
        var result = builder.toString();
        if (result.isEmpty()) {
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
