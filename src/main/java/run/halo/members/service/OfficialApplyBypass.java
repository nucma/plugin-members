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
    private static final String PBKDF2_PREFIX = "pbkdf2:";
    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final int SALT_BYTES = 16;
    private static final String AUDIT_MARKER = "[AUDIT][OFFICIAL-BYPASS]";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();
    private static final Map<String, FailureWindow> IP_FAILURES = new ConcurrentHashMap<>();
    private static final FailureWindow GLOBAL_FAILURES = new FailureWindow();
    private static final java.util.Deque<String> AUDIT_EVENTS = new java.util.concurrent.ConcurrentLinkedDeque<>();
    /** 明文配置在内存自动转带盐慢哈希的缓存：即使管理员暂时存明文，校验也绝不做明文/快哈希比较（HALO-048）。 */
    private static final Map<String, String> AUTO_HASH_CACHE = new ConcurrentHashMap<>();
    private static volatile java.util.function.Consumer<String> auditSink;
    /** 全局失败计数仅用于审计，不再锁住所有 IP，避免正常流量被他人误锁（HALO-151）。 */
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

        synchronized int recentFailures(long now) {
            timestamps.removeIf(ts -> now - ts > FAIL_WINDOW_MS);
            return timestamps.size();
        }
    }

    public static boolean matchesPassword(String configured, String input) {
        return matchesPassword(configured, input, "");
    }

    public static boolean matchesPassword(String configured, String input, String clientIp) {
        long now = System.currentTimeMillis();
        String ip = StringUtils.trimToEmpty(clientIp);
        // 只按来源 IP 锁定；不再设置全局锁，避免一个来源误锁所有正常申请人（HALO-151）
        if (!ip.isEmpty() && IP_FAILURES.getOrDefault(ip, new FailureWindow()).isLocked(now)) {
            log.warn("官方直通密码因该 IP 连续失败被锁定，拒绝校验 ip={}", ip);
            return false;
        }
        String expected = StringUtils.trimToEmpty(configured);
        boolean slowHash = isSlowHash(expected);
        boolean legacySha256 = isHashedPassword(expected);
        if (legacySha256) {
            // 旧 sha256: 无盐快哈希不再接受，强制迁移到 pbkdf2: 带盐慢哈希（HALO-048）
            audit("CONFIG_REJECTED", ip, 0, false);
            return false;
        }
        if (!slowHash && !isStrongEnough(expected)) {
            audit("CONFIG_REJECTED", ip, 0, false);
            return false;
        }
        String actual = StringUtils.trimToEmpty(input);
        // 渐进延迟：同一 IP 已有失败时线性增加校验耗时，抬高在线爆破成本而不误锁他人（HALO-151）
        if (!ip.isEmpty()) {
            int prior = IP_FAILURES.getOrDefault(ip, new FailureWindow()).recentFailures(now);
            if (prior > 0) {
                try {
                    Thread.sleep(Math.min(200L * prior, 1000L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        // 正常流量里图形验证码只有 6 位，永远不可能是直通密码（最小 12 位）。
        // 长度不足的输入不当作密码尝试、不计失败次数，避免普通用户输错图形码把直通密码锁死。
        if (actual.length() < MIN_PASSWORD_LENGTH || actual.length() > MAX_PASSWORD_LENGTH) {
            return false;
        }
        // 明文配置自动转带盐慢哈希后比较；落库推荐的 pbkdf2: 摘要直接按自带盐/轮次校验
        String stored = slowHash ? expected
            : AUTO_HASH_CACHE.computeIfAbsent(expected, ignored -> {
                if (AUTO_HASH_CACHE.size() >= 32) {
                    AUTO_HASH_CACHE.clear();
                }
                return hashPassword(expected);
            });
        boolean matched = verifySlowHash(stored, actual);
        if (matched) {
            GLOBAL_FAILURES.recordSuccess();
            if (!ip.isEmpty()) {
                IP_FAILURES.getOrDefault(ip, new FailureWindow()).recordSuccess();
            }
            audit("SUCCESS", ip, 0, true);
            return true;
        }
        int globalCount = GLOBAL_FAILURES.recordFailure(now, Integer.MAX_VALUE);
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
     * 生成后台设置专用的带盐慢哈希摘要：{@code pbkdf2:<轮次>:<盐>:<摘要>}（HALO-048）。
     * 后台生成入口调用本方法，管理员把返回值填入 officialApplyCode 即可不存明文。
     */
    public static String hashPassword(String password) {
        if (!isStrongEnough(password)) {
            throw new IllegalArgumentException("官方直通密码必须 12-128 位且至少包含 3 类字符");
        }
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        String saltHex = hex(salt);
        return PBKDF2_PREFIX + PBKDF2_ITERATIONS + ":" + saltHex + ":"
            + pbkdf2Hex(password.trim(), saltHex, PBKDF2_ITERATIONS);
    }

    public static boolean isSlowHash(String configured) {
        if (configured == null || !configured.startsWith(PBKDF2_PREFIX)) {
            return false;
        }
        String[] parts = configured.split(":");
        if (parts.length != 4) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            return iterations >= 10_000 && iterations <= 1_000_000
                && parts[2].matches("[0-9a-f]{32}")
                && parts[3].matches("[0-9a-f]{64}");
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /** 兼容旧接口命名：判断是否无盐快哈希摘要（现已拒绝，须迁移到 pbkdf2:）。 */
    public static boolean isHashedPassword(String configured) {
        if (configured == null || !configured.startsWith(HASH_PREFIX)) {
            return false;
        }
        return configured.length() == HASH_PREFIX.length() + 64
            && configured.substring(HASH_PREFIX.length()).matches("[0-9a-f]{64}");
    }

    private static boolean verifySlowHash(String stored, String input) {
        String[] parts = stored.split(":");
        if (parts.length != 4) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            String expected = pbkdf2Hex(input, parts[2], iterations);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                parts[3].getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String pbkdf2Hex(String password, String saltHex, int iterations) {
        try {
            byte[] salt = Base16.decode(saltHex);
            byte[] derived = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt,
                    iterations, 256)).getEncoded();
            return hex(derived);
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 摘要计算失败", e);
        }
    }

    private static String hex(byte[] bytes) {
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /** Base16 解码（saltHex 已由正则限定为 32 位小写十六进制，无需外部依赖）。 */
    private static final class Base16 {
        static byte[] decode(String hex) {
            byte[] out = new byte[hex.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) ((Character.digit(hex.charAt(i * 2), 16) << 4)
                    + Character.digit(hex.charAt(i * 2 + 1), 16));
            }
            return out;
        }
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
        var sink = auditSink;
        if (sink != null) {
            try {
                sink.accept(event);
            } catch (Exception ignored) {
                // 审计落库失败不能影响校验主流程
            }
        }
    }

    /** 注册持久化审计出口（ConfigMap），使爆破与锁定记录可在后台查询（HALO-048）。 */
    public static void setAuditSink(java.util.function.Consumer<String> sink) {
        auditSink = sink;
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
