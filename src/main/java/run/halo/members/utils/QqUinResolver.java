package run.halo.members.utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 QQ 加好友链接里取回 QQ 号。
 *
 * <p>二维码里编码的只是一条 {@code qm.qq.com} 链接，链接里的 token 是加密串，
 * 离线解不出号码；但 QQ 的跳转页会把号码直接写在页面里（{@code var rawuin = 2102732989;}），
 * 所以服务端跟一次跳转、正则取一次就够了，既不用登录也不用扫码。</p>
 *
 * <p>只在服务端做：{@code qm.qq.com} 不返回 CORS 头，浏览器 fetch 必然被拦。</p>
 *
 * <p>安全边界与头像代理一致 —— 只放行 {@code qm.qq.com}、最多两跳且每跳都重新校验主机、
 * 不跟随非 https、限时限量，避免这个匿名接口被当成 SSRF 跳板。</p>
 */
public final class QqUinResolver {

    /** 跳转页里的号码：{@code var rawuin =  2102732989 ;} */
    private static final Pattern RAW_UIN =
        Pattern.compile("var\\s+rawuin\\s*=\\s*(\\d{5,12})");

    private static final String ALLOWED_HOST = "qm.qq.com";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /** 跳转页不到 40KB，留 512KB 余量足够，也防着上游被换成长文。 */
    private static final int MAX_BYTES = 512 * 1024;

    /** 短链 -> /cgi-bin/qm/qr?k= 一跳就够；留一跳给未来的二次跳转。 */
    private static final int MAX_HOPS = 2;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private QqUinResolver() {
    }

    /**
     * @param link 已通过 {@link QqLinkUtils#validate(String)} 的官方加好友链接
     * @return QQ 号；页面里没有号码时为空
     */
    public static Optional<String> resolve(String link) throws IOException, InterruptedException {
        URI current = URI.create(link.trim());
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            HttpResponse<InputStream> response = send(current);
            int status = response.statusCode();

            if (status >= 300 && status < 400) {
                response.body().close();
                URI next = redirectTarget(current, response).orElse(null);
                if (next == null) {
                    return Optional.empty();
                }
                current = next;
                continue;
            }
            if (status != 200) {
                response.body().close();
                throw new IOException("上游返回 " + status);
            }
            try (InputStream body = response.body()) {
                return extractUin(readLimited(body));
            }
        }
        return Optional.empty();
    }

    private static HttpResponse<InputStream> send(URI uri) throws IOException,
        InterruptedException {
        if (!isAllowed(uri)) {
            throw new IOException("链接主机不在允许范围内：" + uri.getHost());
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) "
                + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1")
            .GET()
            .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /**
     * 解析 Location：只接受 {@code qm.qq.com} 的 https 地址。
     * 绝不跟随到其它主机 —— 跳转目标虽然是 QQ 给的，但这个接口是匿名可调的。
     */
    private static Optional<URI> redirectTarget(URI base, HttpResponse<?> response) {
        String location = response.headers().firstValue("location").orElse("");
        if (location.isBlank()) {
            return Optional.empty();
        }
        URI target;
        try {
            target = base.resolve(location.trim());
        } catch (IllegalArgumentException error) {
            return Optional.empty();
        }
        return isAllowed(target) ? Optional.of(target) : Optional.empty();
    }

    private static boolean isAllowed(URI uri) {
        return uri != null
            && "https".equalsIgnoreCase(uri.getScheme())
            && ALLOWED_HOST.equalsIgnoreCase(uri.getHost())
            // 禁止 userinfo、非标准端口与 fragment，与 QqLinkUtils/AvatarProxyUrl 白名单一致（HALO-061）
            && uri.getRawUserInfo() == null
            && uri.getRawFragment() == null
            && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private static Optional<String> extractUin(String html) {
        Matcher matcher = RAW_UIN.matcher(html);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /** 边读边限长，上游不声明 Content-Length 也不会把内存读爆。 */
    private static String readLimited(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);
        byte[] chunk = new byte[16 * 1024];
        int read;
        int total = 0;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > MAX_BYTES) {
                throw new IOException("上游页面超出体积上限");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
