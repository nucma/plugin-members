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
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.StringTemplateResolver;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.NotificationTemplate;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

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

    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;
    private static final TemplateEngine TEMPLATE_ENGINE = buildEngine();

    private static TemplateEngine buildEngine() {
        var resolver = new StringTemplateResolver();
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCacheable(false);
        var engine = new TemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    /**
     * 直发一封邮件。
     *
     * @param reasonType 通知原因（用于定位后台模板）
     * @param attributes 模板变量
     * @param to 收件邮箱
     * @return 投递成功的 Mono；失败时以异常信号返回，由调用方决定如何上报
     */
    public Mono<Void> send(String reasonType, Map<String, Object> attributes, String to) {
        if (to == null || to.isBlank()) {
            return Mono.error(new IllegalArgumentException("收件邮箱不能为空"));
        }
        return Mono.zip(loadTemplate(reasonType), loadSmtp())
            .flatMap(tuple -> {
                var template = tuple.getT1().getSpec().getTemplate();
                var smtp = tuple.getT2();
                String subject = render(template.getTitle(), attributes);
                String html = render(template.getHtmlBody(), attributes);
                if (html == null || html.isBlank()) {
                    html = render(template.getRawBody(), attributes);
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
                        withPluginLoader(() -> doSend(smtp, to, subject, body));
                        return true;
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(SEND_TIMEOUT)
                    .then();
            });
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

    static String render(String template, Map<String, Object> attributes) {
        if (template == null) {
            return null;
        }
        var context = new Context(Locale.CHINA);
        Map<String, Object> safe = new HashMap<>(attributes == null ? Map.of() : attributes);
        safe.entrySet().removeIf(entry -> entry.getValue() == null);
        safe.forEach(context::setVariable);
        // 后台模板历史上用 subscriber.displayName 表示收件人；直发没有订阅关系，补一个等价对象
        // （用 displayName / email 兜底），避免模板报 SpEL 空指针。
        if (!(safe.get("subscriber") instanceof Map)) {
            Map<String, Object> subscriber = new HashMap<>();
            subscriber.put("displayName", StringUtils.defaultString(
                String.valueOf(safe.getOrDefault("displayName", safe.getOrDefault("email", "")))));
            subscriber.put("email", String.valueOf(safe.getOrDefault("email", "")));
            context.setVariable("subscriber", subscriber);
        }
        return TEMPLATE_ENGINE.process(template, context);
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
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setContent(htmlBody, "text/html; charset=UTF-8");
        message.saveChanges();
        Transport.send(message);
    }

    private static String escapeHtml(String raw) {
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    @FunctionalInterface
    interface ThrowingTask {
        void run() throws Exception;
    }

    private record SmtpConfig(String host, int port, String user, String password,
                              String from, String display, String encryption) {}
}
