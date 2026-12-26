package run.halo.members.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;

/**
 * 官方直通密码与一次性提交票据（纯 JVM 内存，不落库、不出现在任何公开接口）。
 *
 * <p>流程：发码接口收到填在图形验证码框里的密码，先与后台 {@code officialApplyCode}
 * 做常量时间比较；命中则不消费图形码、不发邮箱验证码，签发一枚 2 分钟有效、绑定该 QQ 的
 * 一次性 ticket 返回前端；前端跳过邮箱验证码页直接调提交接口，服务端消费 ticket 后
 * 免邮箱码建成员并置为 APPROVED + 审核通知待发送。
 *
 * <p>密码仅当配置长度在 4–24 位之间才生效；票据存内存与图形码、邮箱码同一进程内生命周期。
 * 完整密码只留在服务端比对，公开图形码响应仅下发前 2 位前缀（见 {@link #prefixOf}）供前端放开长度。
 */
public final class OfficialApplyBypass {

    private static final int MIN_PASSWORD_LENGTH = 4;
    private static final int MAX_PASSWORD_LENGTH = 24;
    private static final Duration TICKET_TTL = Duration.ofMinutes(2);
    private static final int MAX_TICKETS = 2000;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();

    private OfficialApplyBypass() {
    }

    public static boolean matchesPassword(String configured, String input) {
        String expected = StringUtils.trimToEmpty(configured);
        if (expected.length() < MIN_PASSWORD_LENGTH || expected.length() > MAX_PASSWORD_LENGTH) {
            return false;
        }
        String actual = StringUtils.trimToEmpty(input);
        if (actual.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            actual.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 给前端解锁输入长度用的前 2 位前缀；仅在密码合法（trim 后 4–24 位）时返回非空，否则空串。
     */
    public static String prefixOf(String configured) {
        String expected = StringUtils.trimToEmpty(configured);
        if (expected.length() < MIN_PASSWORD_LENGTH || expected.length() > MAX_PASSWORD_LENGTH) {
            return "";
        }
        return expected.substring(0, 2);
    }

    public static String issueTicket(String qq) {
        cleanupExpired();
        if (TICKETS.size() >= MAX_TICKETS) {
            TICKETS.clear();
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        TICKETS.put(token, new Ticket(StringUtils.trimToEmpty(qq), Instant.now().plus(TICKET_TTL)));
        return token;
    }

    public static boolean consumeTicket(String token, String qq) {
        if (token == null || token.isBlank() || qq == null || qq.isBlank()) {
            return false;
        }
        Ticket ticket = TICKETS.remove(token.trim());
        return ticket != null
            && Instant.now().isBefore(ticket.expiresAt())
            && ticket.qq().equals(qq.trim());
    }

    static void clearTicketsForTest() {
        TICKETS.clear();
    }

    private static void cleanupExpired() {
        Instant now = Instant.now();
        TICKETS.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
    }

    private record Ticket(String qq, Instant expiresAt) {
    }
}
