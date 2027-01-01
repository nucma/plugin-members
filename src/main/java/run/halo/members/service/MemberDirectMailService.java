package run.halo.members.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.NotificationTemplate;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.infra.ExternalLinkProcessor;

/**
 * 成员插件直发邮件：复用 Halo「系统 → 邮件」里配置的 SMTP，
 * 读取后台「邮箱模板管理」中的 NotificationTemplate 自行渲染并投递，不经过通知中心。
 *
 * <p>模板名与 ReasonType 一一对应：reasonType=apply-code → 模板 template-apply-code。
 * 后台改模板即时生效，无需改插件代码；SMTP 配置也只读 Halo 那一份，站点不用重复配置。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemberDirectMailService {

    static final String SECRET_NAME = "notifier-setting-secret";
    static final String CONFIG_KEY = "default-email-notifier.json";
    static final String TEMPLATE_PREFIX = "template-";

    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration SMTP_IO_TIMEOUT = Duration.ofSeconds(8);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 独立守护线程池执行阻塞 SMTP 投递，超时可真正中断 I/O，不长期占用 Reactor 工作线程（HALO-086）。 */
    private static final java.util.concurrent.ExecutorService SMTP_EXECUTOR =
        java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "member-smtp-send");
            t.setDaemon(true);
            return t;
        });

    private final ReactiveExtensionClient client;
    private final SettingConfigMember settingConfigMember;
    private final ExternalLinkProcessor externalLinkProcessor;

    /**
     * 直发一封邮件。
     *
     * @param reasonType 通知原因（用于定位后台模板）
     * @param attributes 模板变量
     * @param to 收件邮箱
     * @return 投递成功的 Mono；失败时以异常信号返回，由调用方决定如何上报
     */
    public Mono<Void> send(String reasonType, Map<String, Object> attributes, String to) {
        // 只开站内通知、未配置收件邮箱时静默跳过，不刷错误日志（HALO-195）
        if (to == null || to.isBlank()) {
            return Mono.empty();
        }
        return Mono.zip(loadTemplate(reasonType), loadSmtp())
            .timeout(Duration.ofSeconds(10))
            .flatMap(tuple -> {
                var template = tuple.getT1().getSpec().getTemplate();
                var smtp = tuple.getT2();
                Map<String, Object> vars = withBrandDefaults(attributes);
                String subject = sanitizeHeader(render(template.getTitle(), vars));
                String html = render(template.getHtmlBody(), vars);
                if (html == null || html.isBlank()) {
                    html = render(template.getRawBody(), vars);
                    if (html != null && !html.isBlank()) {
                        html = "<div style=\"white-space:pre-wrap;font-family:sans-serif\">"
                            + escapeHtml(html) + "</div>";
                    }
                }
                if (html == null || html.isBlank()) {
                    return Mono.error(new IllegalStateException("邮件模板内容为空: " + reasonType));
                }
                final String body = html;
                return Mono.fromCallable(() -> {
                        // 在独立守护线程里执行并限时等待；超时直接 cancel(true) 中断阻塞 socket I/O（HALO-086）
                        var future = SMTP_EXECUTOR.submit(() -> {
                            withPluginLoader(() -> doSend(smtp, to, subject, body));
                            return true;
                        });
                        try {
                            future.get(SMTP_IO_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
                        } catch (java.util.concurrent.TimeoutException timeout) {
                            future.cancel(true);
                            throw new java.util.concurrent.TimeoutException("SMTP 投递超时，已中断发送线程");
                        } catch (java.util.concurrent.ExecutionException execution) {
                            Throwable cause = execution.getCause();
                            if (cause instanceof Exception exception) {
                                throw exception;
                            }
                            throw new IllegalStateException("SMTP 投递失败", cause);
                        }
                        return true;
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(SEND_TIMEOUT)
                    // 仅对明确的「投递前」连接失败重试一次；超时/已提交投递绝不重试，避免 SMTP 已收信重复发（HALO-053/220）
                    .retryWhen(reactor.util.retry.Retry.backoff(1, Duration.ofSeconds(2))
                        .filter(MemberDirectMailService::isPreDeliveryFailure))
                    .then();
            });
    }

    /**
     * 注入邮件品牌变量；优先使用后台设置，留空时按站点外部基址动态推导，
     * 不再把 nucma.cn 品牌图/域名写死在通知模板里（HALO-078）。
     */
    Map<String, Object> withBrandDefaults(Map<String, Object> attributes) {
        Map<String, Object> vars = new HashMap<>(attributes == null ? Map.of() : attributes);
        var cfg = settingConfigMember.getBasicConfig().blockOptional(Duration.ofSeconds(2)).orElse(null);
        String siteBase = safeExternalBase(externalLinkProcessor.processLink("/"));
        String siteHost = hostOf(siteBase);
        String brandDomain = firstNonBlank(
            cfg == null ? "" : cfg.getMailBrandDomain(), siteHost, "localhost");
        String brandName = firstNonBlank(
            cfg == null ? "" : cfg.getMailBrandName(), brandDomain);
        String brandLogo = firstNonBlank(
            cfg == null ? "" : cfg.getMailBrandLogoUrl(),
            siteBase.isEmpty() ? "" : siteBase + "/themes/theme-nucma/assets/img/nucma-logo.png");
        vars.putIfAbsent("brandDomain", brandDomain);
        vars.putIfAbsent("brandName", brandName);
        vars.putIfAbsent("brandLogoUrl", brandLogo);
        return vars;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value.trim();
            }
        }
        return "";
    }

    private static String safeExternalBase(String url) {
        if (StringUtils.isBlank(url)) {
            return "";
        }
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return "";
        }
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    private static String hostOf(String url) {
        try {
            return java.net.URI.create(url).getHost();
        } catch (Exception ignored) {
            return "";
        }
    }

    private Mono<NotificationTemplate> loadTemplate(String reasonType) {
        return client.fetch(NotificationTemplate.class, TEMPLATE_PREFIX + reasonType)
            .switchIfEmpty(Mono.error(new IllegalStateException("后台邮件模板不存在: " + reasonType)));
    }

    private Mono<SmtpConfig> loadSmtp() {
        return client.fetch(Secret.class, SECRET_NAME)
            .map(secret -> {
                var raw = rawConfig(secret);
                if (raw == null || raw.isBlank()) {
                    throw new IllegalStateException("站点未配置邮件通知器");
                }
                JsonNode sender;
                try {
                    sender = MAPPER.readTree(raw).path("sender");
                } catch (Exception e) {
                    throw new IllegalStateException("站点邮件配置解析失败", e);
                }
                String host = text(sender, "host");
                String user = text(sender, "username");
                String password = text(sender, "password");
                String from = text(sender, "sender");
                String display = text(sender, "displayName");
                String encryption = text(sender, "encryption");
                int port = sender.path("port").asInt(0);
                if (isBlank(host) || isBlank(user) || isBlank(password) || port <= 0
                    || !sender.path("enable").asBoolean(true)) {
                    throw new IllegalStateException("站点邮件通知器未启用或配置不完整");
                }
                return new SmtpConfig(host, port, user, password,
                    isBlank(from) ? user : from, display, encryption);
            })
            .switchIfEmpty(Mono.error(new IllegalStateException("站点未配置邮件通知器")));
    }

    /**
     * 轻量模板渲染：只处理本项目模板用到的几种语法（[(${var})]、简单三元、th:href/text），
     * 不依赖 Thymeleaf/OGNL——插件运行时缺 ognl jar 会让 TemplateEngine.process 抛
     * NoClassDefFoundError 并卡住发信（线上 502 的根因）。
     */
    static String render(String template, Map<String, Object> attributes) {
        if (template == null) {
            return null;
        }
        Map<String, Object> vars = new HashMap<>(attributes == null ? Map.of() : attributes);
        vars.entrySet().removeIf(e -> e.getValue() == null);
        // subscriber.displayName 兼容旧模板
        vars.putIfAbsent("subscriber", Map.of(
            "displayName", String.valueOf(vars.getOrDefault("displayName", vars.getOrDefault("email", "")))));

        String out = template;
        // 1) 内联三元表达式：显式列举模板里出现的全部三元，先替换掉
        out = out.replace("[(${autoApproved ? '已自动通过' : '待审核'})]",
            bool(vars, "autoApproved") ? "已自动通过" : "待审核");
        out = out.replace("[(${reviewResult == 'APPROVED' ? '已通过' : '未通过'})]",
            "APPROVED".equals(vars.get("reviewResult")) ? "已通过" : "未通过");
        out = out.replace("[(${reviewResult == 'APPROVED' ? '已通过，成员已下架' : '未通过'})]",
            "APPROVED".equals(vars.get("reviewResult")) ? "已通过，成员已下架" : "未通过");
        out = out.replace("[(${reviewResult == 'APPROVED' ? '您的下架申请已通过，成员信息已下架。' : '您的下架申请未通过，成员信息保持不变。')})]",
            "APPROVED".equals(vars.get("reviewResult"))
                ? "您的下架申请已通过，成员信息已下架。" : "您的下架申请未通过，成员信息保持不变。");
        out = out.replace("[(${reviewResult == 'APPROVED' ? '' : '驳回理由：' + rejectReason})]",
            "APPROVED".equals(vars.get("reviewResult")) ? "" : "驳回理由：" + escapeHtml(str(vars.get("rejectReason"))));
        String approve = str(vars.get("approveUrl"));
        out = out.replace("[(${approveUrl != null and approveUrl != '' ? '通过申请（免登录）：' + approveUrl : ''})]",
            approve.isEmpty() ? "" : "通过申请（免登录）：" + escapeHtml(approve));
        String reject = str(vars.get("rejectUrl"));
        out = out.replace("[(${rejectUrl != null and rejectUrl != '' ? '驳回申请（免登录）：' + rejectUrl : ''})]",
            reject.isEmpty() ? "" : "驳回申请（免登录）：" + escapeHtml(reject));
        // 2) 简单内联变量：[(${var})] / [($var)]
        out = replaceVars(out, vars);
        // 3) th:href / th:text / th:utext 属性 -> 原生属性
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            out = out.replace("th:href=\"${" + e.getKey() + "}\"",
                "href=\"" + escapeHtml(safeUrl(str(e.getValue()))) + "\"");
        }
        // th:text="${var}" -> 去掉属性并把变量值写进元素文本
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            String attr = "th:text=\"${" + e.getKey() + "}\"";
            int idx;
            while ((idx = out.indexOf(attr)) >= 0) {
                int gt = out.indexOf('>', idx);
                int lt = out.indexOf('<', gt + 1);
                if (gt < 0 || lt < 0) { out = out.replace(attr, ""); break; }
                String val = escapeHtml(str(e.getValue()));
                out = out.substring(0, idx) + out.substring(idx + attr.length(), gt + 1)
                    + val + out.substring(lt);
            }
        }
        out = out.replaceAll("\\s+th:text=\"[^\"]*\"", "");
        out = out.replaceAll("\\s+th:utext=\"[^\"]*\"", "");
        out = out.replaceAll("\\s+th:if=\"[^\"]*\"", "");
        // 普通 href 内联变量同样必须过 scheme 白名单（HALO-054）
        out = sanitizeHrefs(out);
        return out;
    }

    /** 对渲染后所有 href 属性强制 scheme 白名单，防 javascript:/data: 链接注入。 */
    static String sanitizeHrefs(String html) {
        if (html == null) {
            return null;
        }
        var matcher = java.util.regex.Pattern.compile("(\\s+(?:href|src)=\")([^\"]*)(\")")
            .matcher(html);
        var out = new StringBuilder();
        while (matcher.find()) {
            String raw = unescapeHtml(matcher.group(2));
            String safe = matcher.group(1).strip().equals("src=") && raw.toLowerCase(Locale.ROOT)
                .startsWith("data:image/") ? raw : safeUrl(raw);
            matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                matcher.group(1) + escapeHtml(safe) + matcher.group(3)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String unescapeHtml(String value) {
        return value.replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }

    /** 只有明确的投递前网络连接失败才允许重试；超时、SMTP 已接收或业务错误一律不重试。 */
    static boolean isPreDeliveryFailure(Throwable error) {
        if (error instanceof IllegalArgumentException
            || error instanceof IllegalStateException
            || error instanceof java.util.concurrent.TimeoutException
            || error instanceof jakarta.mail.SendFailedException) {
            return false;
        }
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof java.net.ConnectException
                || cursor instanceof java.net.UnknownHostException
                || cursor instanceof java.net.NoRouteToHostException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean bool(Map<String, Object> vars, String key) {
        Object v = vars.get(key);
        return v instanceof Boolean b ? b : "true".equalsIgnoreCase(str(v));
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** 邮件主题净化：去掉 CR/LF/制表等控制字符，防邮件头注入（HALO-054）。 */
    static String sanitizeHeader(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("[\\r\\n\\t\\u0000-\\u001f\\u007f]+", " ").trim();
    }

    /** 链接 scheme 白名单：仅 http/https/mailto 与站内相对路径，其余一律降级为 #（HALO-054）。 */
    static String safeUrl(String value) {
        if (value == null) {
            return "";
        }
        String url = value.trim();
        if (url.isEmpty()) {
            return "";
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) {
            return url;
        }
        if (url.startsWith("/") && !url.startsWith("//")) {
            return url;
        }
        return "#";
    }

    private static final java.util.regex.Pattern VAR_PATTERN =
        java.util.regex.Pattern.compile("\\[\\(\\$\\{?([A-Za-z_][A-Za-z0-9_.-]*)\\}?\\)\\]");

    /** 服务端生成的受信 HTML 片段（如认领按钮），原样输出；其余变量一律 HTML 转义，防用户输入注入。 */
    private static final java.util.Set<String> RAW_HTML_KEYS = java.util.Set.of("claimButtonHtml");

    /**
     * 把 [(${name})] / [($name)] 替换为变量值（保留已处理过的三元结果）。
     * 单遍扫描替换：变量值里即使含有 [(${other})] 也不会被二次替换；非受信值按 HTML 文本转义。
     */
    private static String replaceVars(String text, Map<String, Object> vars) {
        var matcher = VAR_PATTERN.matcher(text);
        var out = new java.lang.StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            if (!vars.containsKey(key)) {
                matcher.appendReplacement(out,
                    java.util.regex.Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String value = str(vars.get(key));
            String replacement = RAW_HTML_KEYS.contains(key) ? value : escapeHtml(value);
            matcher.appendReplacement(out,
                java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String rawConfig(Secret secret) {
        if (secret.getStringData() != null && secret.getStringData().get(CONFIG_KEY) != null) {
            return secret.getStringData().get(CONFIG_KEY);
        }
        if (secret.getData() != null && secret.getData().get(CONFIG_KEY) != null) {
            return new String(secret.getData().get(CONFIG_KEY), StandardCharsets.UTF_8);
        }
        return null;
    }

    private static String text(JsonNode node, String name) {
        var value = node.path(name);
        return value.isMissingNode() || value.isNull() ? "" : value.asText();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 在插件类加载器下执行 JakartaMail，结束后还原 TCCL。 */
    static void withPluginLoader(ThrowingTask task) throws Exception {
        var thread = Thread.currentThread();
        var old = thread.getContextClassLoader();
        thread.setContextClassLoader(MemberDirectMailService.class.getClassLoader());
        try {
            task.run();
        } finally {
            thread.setContextClassLoader(old);
        }
    }

    private static void doSend(SmtpConfig cfg, String to, String subject, String htmlBody)
        throws Exception {
        var props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.host", cfg.host());
        props.put("mail.smtp.port", String.valueOf(cfg.port()));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        if ("SSL".equalsIgnoreCase(cfg.encryption())) {
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
            props.put("mail.smtp.socketFactory.port", String.valueOf(cfg.port()));
        } else if ("TLS".equalsIgnoreCase(cfg.encryption())) {
            props.put("mail.smtp.starttls.enable", "true");
            // 必须升级成功，否则服务端不支持 STARTTLS 时会静默明文投递
            props.put("mail.smtp.starttls.required", "true");
        }
        var session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(cfg.user(), cfg.password());
            }
        });
        var message = new MimeMessage(session);
        var fromAddress = isBlank(cfg.display())
            ? new InternetAddress(cfg.from())
            : new InternetAddress(cfg.from(), cfg.display(), StandardCharsets.UTF_8.name());
        message.setFrom(fromAddress);
        // 收件地址严格按单个地址解析：成员邮箱字段若被污染成「a@x,b@y」，不能再扩成多收件人
        if (isBlank(to) || to.indexOf(',') >= 0 || to.indexOf(';') >= 0
            || to.indexOf(' ') >= 0 || to.indexOf('\n') >= 0 || to.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("收件地址不是有效的单个邮箱");
        }
        var recipient = new InternetAddress(to.trim());
        recipient.validate();
        message.setRecipient(Message.RecipientType.TO, recipient);
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setContent(htmlBody, "text/html; charset=UTF-8");
        message.saveChanges();
        Transport.send(message);
    }

    private static String escapeHtml(String raw) {
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }

    @FunctionalInterface
    interface ThrowingTask {
        void run() throws Exception;
    }

    private record SmtpConfig(String host, int port, String user, String password,
                              String from, String display, String encryption) {}
}
