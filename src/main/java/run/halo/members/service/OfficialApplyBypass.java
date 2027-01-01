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
    private static final int MAX_FAILURE_IPS = 1000;
    private static final int MAX_AUDIT_EVENTS = 200;
    private static final String HASH_PREFIX = "sha256:";
    private static final String AUDIT_MARKER = "[AUDIT][OFFICIAL-BYPASS]";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();
    private static final Map<String, FailureWindow> IP_FAILURES = new ConcurrentHashMap<>();
    private static final FailureWindow GLOBAL_FAILURES = new FailureWindow();
    private static final java.util.Deque<String> AUDIT_EVENTS = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static volatile long globalLockedUntil;

    private OfficialApplyBypass() {
    }

    private static final class FailureWindow {
        private final Deque<Long> timestamps = new ArrayDeque<>();
        private long lockedUntil;

        synchronized boolean isLocked(long now) {
            return now < lockedUntil;
        }

        synchronized int recordFailure(long now, int limit) {
            timestamps.removeIf(ts -> now - ts > FAIL_WINDOW_MS);
            timestamps.addLast(now);
            if (timestamps.size() >= limit) {
                lockedUntil = now + LOCK_MS;
            }
            return timestamps.size();
        }

        synchronized void recordSuccess() {
            timestamps.clear();
            lockedUntil = 0;
        }

        synchronized long lastFailure() {
            return timestamps.isEmpty() ? 0L : timestamps.getLast();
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
        boolean hashed = isHashedPassword(expected);
        if (!hashed && !isStrongEnough(expected)) {
            audit("CONFIG_REJECTED", ip, 0, false);
            return false;
        }
        String actual = StringUtils.trimToEmpty(input);
        // 正常流量里图形验证码只有 5 位，永远不可能是直通密码（最小 12 位）。
        // 长度不足的输入不当作密码尝试、不计失败次数，避免普通用户输错图形码把直通密码全局锁死。
        if (actual.length() < MIN_PASSWORD_LENGTH || actual.length() > MAX_PASSWORD_LENGTH) {
            return false;
        }
        String expectedDigest = hashed
            ? expected.substring(HASH_PREFIX.length())
            : expected;
        String inputDigest = hashed ? sha256Hex(actual) : actual;
        boolean matched = MessageDigest.isEqual(
            expectedDigest.getBytes(StandardCharsets.UTF_8),
            inputDigest.getBytes(StandardCharsets.UTF_8));
        if (matched) {
            GLOBAL_FAILURES.recordSuccess();
            if (!ip.isEmpty()) {
                IP_FAILURES.getOrDefault(ip, new FailureWindow()).recordSuccess();
            }
            audit("SUCCESS", ip, 0, true);
            return true;
        }
        int globalCount = GLOBAL_FAILURES.recordFailure(now, GLOBAL_FAIL_LIMIT);
        if (globalCount >= GLOBAL_FAIL_LIMIT) {
            globalLockedUntil = now + LOCK_MS;
            audit("GLOBAL_LOCKED", ip, globalCount, false);
        }
        int ipCount = 0;
        if (!ip.isEmpty()) {
            boundFailureWindows(now);
            ipCount = IP_FAILURES.computeIfAbsent(ip, ignored -> new FailureWindow())
                .recordFailure(now, IP_FAIL_LIMIT);
        }
        audit("FAILED", ip, globalCount, ipCount);
        return false;
    }

    /**
     * 生成可存入普通 Setting 的口令摘要（sha256: + 64 位十六进制）。
     * 后台配置该摘要而非明文后，站点配置中不再保存可直接使用的直通口令（HALO-048）。
     */
    public static String hashPassword(String password) {
        if (!isStrongEnough(password)) {
            throw new IllegalArgumentException("官方直通密码必须 12-128 位且至少包含 3 类字符");
        }
        return HASH_PREFIX + sha256Hex(password.trim());
    }

    public static boolean isHashedPassword(String configured) {
        if (configured == null || !configured.startsWith(HASH_PREFIX)) {
            return false;
        }
        return configured.length() == HASH_PREFIX.length() + 64
            && configured.substring(HASH_PREFIX.length()).matches("[0-9a-f]{64}");
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void boundFailureWindows(long now) {
        if (IP_FAILURES.size() < MAX_FAILURE_IPS) {
            return;
        }
        IP_FAILURES.entrySet().removeIf(entry -> {
            long last = entry.getValue().lastFailure();
            return now - last > FAIL_WINDOW_MS || !entry.getValue().isLocked(now);
        });
        while (IP_FAILURES.size() >= MAX_FAILURE_IPS) {
            String oldest = IP_FAILURES.keySet().iterator().next();
            IP_FAILURES.remove(oldest);
        }
    }

    /** 结构化审计记录（不写任何口令或摘要内容），既能日志留痕也可供管理端核验。 */
    private static void audit(String action, String ip, int globalFailures, boolean success) {
        audit(action, ip, globalFailures, 0, success);
    }

    private static void audit(String action, String ip, int globalFailures, int ipFailures) {
        audit(action, ip, globalFailures, ipFailures, false);
    }

    private static void audit(String action, String ip, int globalFailures, int ipFailures,
        boolean success) {
        String event = java.time.Instant.now() + " " + AUDIT_MARKER
            + " action=" + action + " ip=" + ip
            + " globalFailures=" + globalFailures + " ipFailures=" + ipFailures
            + " success=" + success;
        while (AUDIT_EVENTS.size() >= MAX_AUDIT_EVENTS) {
            AUDIT_EVENTS.pollFirst();
        }
        AUDIT_EVENTS.addLast(event);
        log.warn("{}", event);
    }

    /** 最近审计事件快照（只读），用于管理端核验爆破尝试与锁定记录。 */
    public static java.util.List<String> recentAuditEvents() {
        return java.util.List.copyOf(AUDIT_EVENTS);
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
        AUDIT_EVENTS.clear();
    }

    private static void cleanupExpired() {
        Instant now = Instant.now();
        TICKETS.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
    }

    private record Ticket(String qq, Instant expiresAt) {
    }
}
