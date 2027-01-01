package run.halo.members.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 官方直通密码与一次性提交票据（纯 JVM 内存，不落库、不出现在任何公开接口）。
 *
 * <p>密码必须至少 12 位，任何情况下都不向公开接口下发密码前缀或片段；
 * 连续失败触发单 IP 与全局锁定并留审计日志，避免离线爆破。</p>
 */
public final class OfficialApplyBypass {

    private static final Logger log = LoggerFactory.getLogger(OfficialApplyBypass.class);

    public static final int MIN_PASSWORD_LENGTH = 12;
    public static final int MAX_PASSWORD_LENGTH = 128;
    private static final Duration TICKET_TTL = Duration.ofMinutes(2);
    private static final int MAX_TICKETS = 2000;

    private static final int IP_FAIL_LIMIT = 5;
    private static final int GLOBAL_FAIL_LIMIT = 10;
    private static final long FAIL_WINDOW_MS = 5L * 60L * 1000L;
    private static final long LOCK_MS = 5L * 60L * 1000L;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();
    private static final Map<String, FailureWindow> IP_FAILURES = new ConcurrentHashMap<>();
    private static final FailureWindow GLOBAL_FAILURES = new FailureWindow();
    private static volatile long globalLockedUntil;

    private OfficialApplyBypass() {
    }

    private static final class FailureWindow {
        private final Deque<Long> timestamps = new ArrayDeque<>();
        private long lockedUntil;

        synchronized boolean isLocked(long now) {
            return now < lockedUntil;
        }

        synchronized int recordFailure(long now) {
            timestamps.removeIf(ts -> now - ts > FAIL_WINDOW_MS);
            timestamps.addLast(now);
            if (timestamps.size() >= IP_FAIL_LIMIT) {
                lockedUntil = now + LOCK_MS;
            }
            return timestamps.size();
        }

        synchronized void recordSuccess() {
            timestamps.clear();
            lockedUntil = 0;
        }
    }

    public static boolean matchesPassword(String configured, String input) {
        return matchesPassword(configured, input, "");
    }

    public static boolean matchesPassword(String configured, String input, String clientIp) {
        long now = System.currentTimeMillis();
        String ip = StringUtils.trimToEmpty(clientIp);
        if (now < globalLockedUntil
            || (!ip.isEmpty() && IP_FAILURES.getOrDefault(ip, new FailureWindow()).isLocked(now))) {
            log.warn("官方直通密码因连续失败被锁定，拒绝校验 ip={}", ip);
            return false;
        }
        String expected = StringUtils.trimToEmpty(configured);
        if (!isStrongEnough(expected)) {
            return false;
        }
        String actual = StringUtils.trimToEmpty(input);
        // 正常流量里图形验证码只有 5 位，永远不可能是直通密码（最小 12 位）。
        // 长度不足的输入不当作密码尝试、不计失败次数，避免普通用户输错图形码把直通密码全局锁死。
        if (actual.length() < MIN_PASSWORD_LENGTH) {
            return false;
        }
        boolean matched = MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            actual.getBytes(StandardCharsets.UTF_8));
        if (matched) {
            GLOBAL_FAILURES.recordSuccess();
            if (!ip.isEmpty()) {
                IP_FAILURES.getOrDefault(ip, new FailureWindow()).recordSuccess();
            }
            return true;
        }
        int globalCount = GLOBAL_FAILURES.recordFailure(now);
        if (globalCount >= GLOBAL_FAIL_LIMIT) {
            globalLockedUntil = now + LOCK_MS;
        }
        if (!ip.isEmpty()) {
            IP_FAILURES.computeIfAbsent(ip, ignored -> new FailureWindow()).recordFailure(now);
        }
        log.warn("官方直通密码校验失败，累计失败次数 global={} ip={}", globalCount, ip);
        return false;
    }

    /** 永不下发任何密码片段；保留方法签名仅为兼容既有响应结构。 */
    public static String prefixOf(String configured) {
        return "";
    }

    /**
     * 口令强度门槛：12-128 位，且至少包含大写/小写/数字/符号中的 3 类。
     * 12 位纯数字只有 10^12 组合且可离线加速，按弱口令直接拒绝（HALO-048）。
     */
    public static boolean isStrongEnough(String password) {
        if (password == null) {
            return false;
        }
        int length = password.length();
        if (length < MIN_PASSWORD_LENGTH || length > MAX_PASSWORD_LENGTH) {
            return false;
        }
        boolean lower = false;
        boolean upper = false;
        boolean digit = false;
        boolean symbol = false;
        for (int i = 0; i < length; i++) {
            char c = password.charAt(i);
            if (c >= 'a' && c <= 'z') {
                lower = true;
            } else if (c >= 'A' && c <= 'Z') {
                upper = true;
            } else if (c >= '0' && c <= '9') {
                digit = true;
            } else {
                symbol = true;
            }
        }
        int classes = (lower ? 1 : 0) + (upper ? 1 : 0) + (digit ? 1 : 0) + (symbol ? 1 : 0);
        return classes >= 3;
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
        IP_FAILURES.clear();
        GLOBAL_FAILURES.recordSuccess();
        globalLockedUntil = 0;
    }

    private static void cleanupExpired() {
        Instant now = Instant.now();
        TICKETS.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
    }

    private record Ticket(String qq, Instant expiresAt) {
    }
}
