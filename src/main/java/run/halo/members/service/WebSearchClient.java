package run.halo.members.service;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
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
import javax.net.ssl.SSLException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import io.netty.handler.ssl.SslContext;
import io.netty.util.concurrent.EventExecutor;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import reactor.netty.tcp.TcpSslContextSpec;
import io.netty.util.concurrent.Promise;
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

    /**
     * 固定已校验公网地址的 DNS 解析器（HALO-056）：单次解析后即用于真实 TCP 连接，
     * 连接阶段不再二次解析，从根上消除 DNS rebinding TOCTOU；任一解析地址非公网即拒绝。
     */
    private static final AddressResolverGroup<InetSocketAddress> PINNED_PUBLIC_DNS =
        new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return new AbstractAddressResolver<>(executor) {
                    @Override
                    protected boolean doIsResolved(InetSocketAddress address) {
                        return !address.isUnresolved();
                    }

                    @Override
                    protected void doResolve(InetSocketAddress unresolved,
                        Promise<InetSocketAddress> promise) {
                        resolvePinned(unresolved, promise, false);
                    }

                    @Override
                    protected void doResolveAll(InetSocketAddress unresolved,
                        Promise<List<InetSocketAddress>> promise) {
                        resolvePinned(unresolved, promise, true);
                    }
                };
            }
        };

    @SuppressWarnings("unchecked")
    private static <T> void resolvePinned(InetSocketAddress unresolved, Promise<T> promise,
        boolean all) {
        // DNS 解析放到 boundedElastic，绝不在 Netty 事件循环上同步解析；
        // 解析结果随即 pin 到连接，杜绝二次解析/ rebinding（HALO-056）
        String host = unresolved.getHostString();
        run.halo.members.AsyncTaskRegistry.track(
            reactor.core.publisher.Mono.fromCallable(() -> validatedPublicAddresses(host))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .subscribe(addresses -> {
                if (addresses.isEmpty()) {
                    promise.tryFailure(new UnknownHostException("拒绝连接非公网地址: " + host));
                    return;
                }
                if (all) {
                    var result = new ArrayList<InetSocketAddress>(addresses.size());
                    for (var addr : addresses) {
                        result.add(pinnedAddress(host, addr, unresolved.getPort()));
                    }
                    promise.trySuccess((T) result);
                } else {
                    promise.trySuccess((T) pinnedAddress(host, addresses.get(0), unresolved.getPort()));
                }
            }, promise::tryFailure));
    }

    /**
     * 保留原始主机名的已解析地址：连接固定到校验过的 IP，同时让 TLS SNI 与证书校验
     * 继续使用原始域名，避免 pin IP 后 HTTPS 握手 SNI 丢失（HALO-056）。
     */
    static InetSocketAddress pinnedAddress(String host, InetAddress pinned, int port) {
        try {
            return new InetSocketAddress(
                InetAddress.getByAddress(host, pinned.getAddress()), port);
        } catch (UnknownHostException error) {
            return new InetSocketAddress(pinned, port);
        }
    }

    private static List<InetAddress> validatedPublicAddresses(String host) throws UnknownHostException {
        if (host == null || host.isBlank()) {
            return List.of();
        }
        var lower = host.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[") && lower.endsWith("]")) {
            lower = lower.substring(1, lower.length() - 1);
        }
        if (lower.equals("localhost") || lower.endsWith(".localhost")
            || lower.endsWith(".local") || lower.endsWith(".internal")
            || lower.equals("metadata.google.internal")) {
            return List.of();
        }
        var ipv4 = parseLooseIpv4(lower);
        if (ipv4 != null) {
            return isPublicIpv4(ipv4) ? List.of(InetAddress.getByName(lower)) : List.of();
        }
        if (lower.contains(":")) {
            var addr = InetAddress.getByName("[" + lower + "]");
            return isPublicAddress(addr) ? List.of(addr) : List.of();
        }
        if (looksNumericHost(lower)) {
            return List.of();
        }
        var resolved = List.of(InetAddress.getAllByName(lower));
        for (var addr : resolved) {
            if (!isPublicAddress(addr)) {
                return List.of();
            }
        }
        return resolved;
    }

    /**
     * 显式启用 HTTPS 端点身份校验（SNI + 证书主机名），与 pin IP 的解析器配合：
     * 连接打到已校验的公网 IP，但 TLS 握手仍用原始域名（HALO-056）。
     */
    static TcpSslContextSpec httpsClientSsl() {
        return TcpSslContextSpec.forClient()
            .configure(builder -> builder.endpointIdentificationAlgorithm("HTTPS"));
    }

    /**
     * 生成已启用的 Netty SslContext 再交给 SslProvider（HALO-056）：
     * reactor-netty 1.4 移除了 {@code sslContext(ProtocolSslContextSpec)} 重载，
     * 直接传 SslContext 的调用在 1.0～1.4 均存在，避免插件在生产 Halo 2.28.2 启动 NoSuchMethodError。
     */
    static SslContext httpsSslContext() {
        try {
            return httpsClientSsl().sslContext();
        } catch (SSLException error) {
            throw new IllegalStateException("HTTPS 客户端 SSL 上下文初始化失败", error);
        }
    }

    // 不自动跟随重定向：每一跳都先用 isSafe 重新校验目标地址，并用固定公网 IP 解析器连接
    private final WebClient htmlClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(
            HttpClient.create().followRedirect(false).responseTimeout(Duration.ofSeconds(8))
                .resolver(PINNED_PUBLIC_DNS)
                .secure(ssl -> ssl.sslContext(httpsSslContext()))))
        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(1536 * 1024))
        .build();

    private final WebClient redirectClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(
            HttpClient.create().followRedirect(false).responseTimeout(Duration.ofSeconds(5))
                .resolver(PINNED_PUBLIC_DNS)
                .secure(ssl -> ssl.sslContext(httpsSslContext()))))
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
        return getFollowing(uri, 0)
            .timeout(Duration.ofSeconds(10))
            .onErrorReturn("");
    }

    /** 逐跳抓取：最多 5 跳，每跳先校验目标地址，重定向到内网/私有地址直接放弃。 */
    private Mono<String> getFollowing(String uri, int depth) {
        if (depth > 5 || !isSafe(uri)) {
            return Mono.just("");
        }
        return browserHeaders(htmlClient.get().uri(URI.create(uri)))
            .exchangeToMono(resp -> {
                if (resp.statusCode().is3xxRedirection()) {
                    String location = resp.headers().asHttpHeaders().getFirst("Location");
                    return resp.releaseBody().then(Mono.defer(() -> {
                        String next = resolveLocation(uri, location);
                        return next.isEmpty() ? Mono.just("") : getFollowing(next, depth + 1);
                    }));
                }
                return resp.bodyToMono(byte[].class)
                    .defaultIfEmpty(new byte[0])
                    .map(WebSearchClient::decodeHtml);
            });
    }

    private static String resolveLocation(String base, String location) {
        if (location == null || location.isBlank()) {
            return "";
        }
        try {
            return URI.create(base).resolve(location.trim()).toString();
        } catch (Exception e) {
            return "";
        }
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
        return fetchFollowing(url, school, 0)
            .timeout(Duration.ofSeconds(10))
            .onErrorReturn("");
    }

    private Mono<String> fetchFollowing(String url, String school, int depth) {
        if (depth > 5 || !isSafe(url)) {
            return Mono.just("");
        }
        return browserHeaders(htmlClient.get().uri(URI.create(url)))
            .exchangeToMono(resp -> {
                if (resp.statusCode().is3xxRedirection()) {
                    String location = resp.headers().asHttpHeaders().getFirst("Location");
                    return resp.releaseBody().then(Mono.defer(() -> {
                        String next = resolveLocation(url, location);
                        return next.isEmpty() ? Mono.just("") : fetchFollowing(next, school, depth + 1);
                    }));
                }
                return resp.bodyToMono(byte[].class)
                    .defaultIfEmpty(new byte[0])
                    .map(bytes -> excerpt(plainText(decodeHtml(bytes)), school));
            });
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

    /** 供调用方（及单测替身）判断链接是否允许抓取：默认委托 {@link #isSafe(String)}。 */
    public boolean isAllowedUrl(String url) {
        return isSafe(url);
    }

    /**
     * 只放公网地址：拦截本地域名、IPv4 私网/回环/链路本地/CGNAT/保留段（含整数、十六进制、
     * 八进制、缩写等非常规写法）、IPv6 私网/回环/ULA/映射地址，并对域名做 DNS 解析后逐个地址校验。
     */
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
            // 与实际 TCP 连接共用同一套解析与校验口径；解析失败 fail-closed（HALO-056）
            return !validatedPublicAddresses(host).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** 域名是否只由数字/点/0x 组成（可能是被编码过的 IP）。 */
    private static boolean looksNumericHost(String host) {
        if (host.matches("0[xX][0-9a-fA-F]+") || host.matches("[0-9]+")) {
            return true;
        }
        var parts = host.split("\\.", -1);
        if (parts.length < 2) {
            return false;
        }
        for (var part : parts) {
            if (part.isEmpty() || !(part.matches("[0-9]+") || part.matches("0[xX][0-9a-fA-F]+"))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 解析 inet_aton 风格 IPv4（1-4 段，支持十进制、八进制 0 前缀、十六进制 0x 前缀）。
     * 返回 0.0.0.0 .. 255.255.255.255 的无符号整数值；不是合法 IPv4 返回 null。
     */
    static Long parseLooseIpv4(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        var parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            var part = parts[i];
            if (part.isEmpty()) {
                return null;
            }
            try {
                long value;
                if (part.startsWith("0x") || part.startsWith("0X")) {
                    if (part.length() == 2 || !part.substring(2).matches("[0-9a-fA-F]+")) {
                        return null;
                    }
                    value = Long.parseLong(part.substring(2), 16);
                } else if (part.length() > 1 && part.startsWith("0")) {
                    if (!part.matches("[0-7]+")) {
                        return null;
                    }
                    value = Long.parseLong(part, 8);
                } else if (part.matches("[0-9]+")) {
                    value = Long.parseLong(part);
                } else {
                    return null;
                }
                values[i] = value;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (parts.length == 1) {
            return values[0] <= 0xFFFFFFFFL ? values[0] : null;
        }
        long result = 0;
        for (int i = 0; i < parts.length - 1; i++) {
            if (values[i] > 0xFF) {
                return null;
            }
            result |= values[i] << (8 * (4 - i - 1));
        }
        long last = values[parts.length - 1];
        long lastMax = (1L << (8 * (5 - parts.length))) - 1;
        if (last > lastMax) {
            return null;
        }
        result |= last;
        return result;
    }

    static boolean isPublicIpv4(long value) {
        int a = (int) ((value >> 24) & 0xFF);
        int b = (int) ((value >> 16) & 0xFF);
        int c = (int) ((value >> 8) & 0xFF);
        if (a == 0 || a == 10 || a == 127 || a >= 224) {
            return false;
        }
        if (a == 100 && b >= 64 && b <= 127) { // CGNAT 100.64/10
            return false;
        }
        if (a == 169 && b == 254) { // 链路本地/元数据
            return false;
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return false;
        }
        if (a == 192 && b == 168) {
            return false;
        }
        if (a == 192 && b == 0 && (c == 0 || c == 2)) { // 192.0.0/24, 192.0.2/24
            return false;
        }
        if (a == 192 && b == 0 && c == 2) {
            return false;
        }
        if (a == 198 && (b == 18 || b == 19)) { // 基准测试 198.18/15
            return false;
        }
        if (a == 198 && b == 51 && c == 100) {
            return false;
        }
        if (a == 203 && b == 0 && c == 113) {
            return false;
        }
        return true;
    }

    static boolean isPublicAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return false;
        }
        if (addr instanceof Inet4Address) {
            return isPublicIpv4(bytesToLong(addr.getAddress()));
        }
        if (addr instanceof Inet6Address) {
            byte[] bytes = addr.getAddress();
            int first = bytes[0] & 0xFF;
            // fc00::/7 唯一本地地址（ULA）
            if ((first & 0xFE) == 0xFC) {
                return false;
            }
            // ::ffff:a.b.c.d IPv4 映射地址：按 IPv4 规则校验
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                long v4 = ((long) (bytes[12] & 0xFF) << 24) | ((long) (bytes[13] & 0xFF) << 16)
                    | ((long) (bytes[14] & 0xFF) << 8) | (bytes[15] & 0xFF);
                return isPublicIpv4(v4);
            }
            // 64:ff9b::/96 NAT64：取内嵌 IPv4 校验
            if (first == 0x00 && bytes[1] == 0x64 && (bytes[2] & 0xFF) == 0xFF
                && (bytes[3] & 0xFF) == 0x9B) {
                long v4 = ((long) (bytes[12] & 0xFF) << 24) | ((long) (bytes[13] & 0xFF) << 16)
                    | ((long) (bytes[14] & 0xFF) << 8) | (bytes[15] & 0xFF);
                return isPublicIpv4(v4);
            }
            // 2002::/16 6to4：bytes[2..5] 内嵌 IPv4，不能因外层 2002:: 是公网就放行内网（HALO-056）
            if (first == 0x20 && bytes[1] == 0x02) {
                long v4 = ((long) (bytes[2] & 0xFF) << 24) | ((long) (bytes[3] & 0xFF) << 16)
                    | ((long) (bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
                return isPublicIpv4(v4);
            }
            // 2001:0000::/32 Teredo：bytes[12..15] 内嵌 IPv4 按位取反
            if (first == 0x20 && bytes[1] == 0x01 && bytes[2] == 0 && bytes[3] == 0) {
                long v4 = ((long) ((~bytes[12]) & 0xFF) << 24)
                    | ((long) ((~bytes[13]) & 0xFF) << 16)
                    | ((long) ((~bytes[14]) & 0xFF) << 8) | ((~bytes[15]) & 0xFF);
                return isPublicIpv4(v4);
            }
            return true;
        }
        return false;
    }

    private static long bytesToLong(byte[] bytes) {
        long value = 0;
        for (int i = 0; i < 4 && i < bytes.length; i++) {
            value = (value << 8) | (bytes[i] & 0xFF);
        }
        return value;
    }

}
