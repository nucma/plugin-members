package run.halo.members.security.captcha;

import jakarta.annotation.PreDestroy;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * In-memory store for issued challenges. Every answer is consumed on the first verification
 * attempt, so a captured identifier cannot be replayed or brute forced.
 *
 * <p>Challenges are bound to the purpose (self-service flow) and client IP that requested
 * them: an answer issued for one flow cannot be replayed against another flow or from a
 * different address. When the store reaches capacity the oldest live challenge is evicted
 * instead of rejecting the whole site with 503.
 *
 * @author Sky
 * @since 1.5.0
 */
@Component
public class MemberCaptchaStore {

    static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    static final int MAX_CHALLENGES = 10_000;
    private static final int IDENTIFIER_BYTES = 24;
    /** 满额淘汰只扫头部有限条目，耗时与总量无关（HALO-305）。 */
    private static final int EVICTION_SCAN_LIMIT = 64;

    /** Insertion-ordered so capacity eviction can drop the oldest live challenge. */
    private final Map<String, Challenge> challenges = new LinkedHashMap<>();
    private final Clock clock;
    private final int capacity;
    private final Supplier<String> identifierSupplier;

    public MemberCaptchaStore() {
        var secureRandom = new SecureRandom();
        this.clock = Clock.systemUTC();
        this.capacity = MAX_CHALLENGES;
        this.identifierSupplier = () -> {
            byte[] bytes = new byte[IDENTIFIER_BYTES];
            secureRandom.nextBytes(bytes);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        };
    }

    MemberCaptchaStore(Clock clock, int capacity, Supplier<String> identifierSupplier) {
        this.clock = clock;
        this.capacity = capacity;
        this.identifierSupplier = identifierSupplier;
    }

    public synchronized String issue(String purpose, String clientIp, String answer,
        String previousIdentifier) {
        Instant now = clock.instant();
        evictExpiredHead(now);
        if (previousIdentifier != null) {
            challenges.remove(previousIdentifier);
        }
        // 头部有界淘汰：LinkedHashMap 按插入（=过期）顺序排列，只扫头部 64 条优先找同 IP 最旧挑战；
        // 找不到就直接淘汰头部最旧条目，耗时与总量无关（HALO-060/305）。
        String ipKey = String.valueOf(clientIp);
        while (challenges.size() >= Math.max(1, capacity)) {
            String victim = null;
            int scanned = 0;
            for (var entry : challenges.entrySet()) {
                if (scanned++ >= EVICTION_SCAN_LIMIT) {
                    break;
                }
                if (entry.getValue().clientIp().equals(ipKey)) {
                    victim = entry.getKey();
                    break;
                }
            }
            if (victim == null) {
                victim = challenges.keySet().iterator().next();
            }
            challenges.remove(victim);
        }

        String identifier;
        do {
            identifier = identifierSupplier.get();
        } while (challenges.containsKey(identifier));
        challenges.put(identifier, new Challenge(
            String.valueOf(purpose), String.valueOf(clientIp),
            answer.toUpperCase(Locale.ROOT), now.plus(CHALLENGE_TTL)));
        return identifier;
    }

    /** Legacysignature without purpose/IP binding. */
    public synchronized String issue(String answer, String previousIdentifier) {
        return issue("", "", answer, previousIdentifier);
    }

    public synchronized boolean verifyAndConsume(String purpose, String clientIp,
        String identifier, String submittedAnswer) {
        if (identifier == null) {
            return false;
        }
        Challenge challenge = challenges.remove(identifier);
        if (challenge == null || !clock.instant().isBefore(challenge.expiresAt())) {
            return false;
        }
        // 用途或来源 IP 不匹配：直接作废，不给出「验证码存在但用错地方」的区别信号
        if (!challenge.purpose().equals(String.valueOf(purpose))
            || !challenge.clientIp().equals(String.valueOf(clientIp))) {
            return false;
        }
        String normalized = submittedAnswer == null ? "" : submittedAnswer.trim();
        if (normalized.length() != MemberCaptchaGenerator.ANSWER_LENGTH
            || !normalized.chars().allMatch(character -> character < 128)) {
            return false;
        }
        return challenge.normalizedAnswer().equalsIgnoreCase(normalized);
    }

    /** Legacy signature without purpose/IP binding. */
    public synchronized boolean verifyAndConsume(String identifier, String submittedAnswer) {
        return verifyAndConsume("", "", identifier, submittedAnswer);
    }

    @PreDestroy
    public synchronized void clear() {
        challenges.clear();
    }

    synchronized int size() {
        return challenges.size();
    }

    /** 所有挑战 TTL 相同，插入顺序即过期顺序，只需从头部移除过期项（O(过期数)）。 */
    private void evictExpiredHead(Instant now) {
        while (!challenges.isEmpty()) {
            var first = challenges.entrySet().iterator().next();
            if (now.isBefore(first.getValue().expiresAt())) {
                break;
            }
            challenges.remove(first.getKey());
        }
    }

    private record Challenge(String purpose, String clientIp, String normalizedAnswer,
                             Instant expiresAt) {
    }

    public static final class CapacityExceededException extends RuntimeException {
    }
}
