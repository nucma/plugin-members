package run.halo.members.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import run.halo.members.support.MutableClock;

class MemberCaptchaStoreTest {

    @Test
    void shouldTrimCompareCaseInsensitivelyAndConsumeEveryAttempt() {
        var store = store(10);

        String correct = store.issue("AbC258", null);
        assertThat(store.verifyAndConsume(correct, " abc258 ")).isTrue();
        assertThat(store.verifyAndConsume(correct, "AbC258")).isFalse();

        String incorrect = store.issue("AbC258", null);
        assertThat(store.verifyAndConsume(incorrect, "xxxxxx")).isFalse();
        assertThat(store.verifyAndConsume(incorrect, "AbC258")).isFalse();

        String malformed = store.issue("AbC258", null);
        assertThat(store.verifyAndConsume(malformed, "ＡＢＣ２５")).isFalse();
        assertThat(store.verifyAndConsume(malformed, "AbC258")).isFalse();
    }

    @Test
    void shouldRejectMissingIdentifierAndMalformedAnswer() {
        var store = store(10);
        String id = store.issue("ABCDEF", null);

        assertThat(store.verifyAndConsume(null, "ABCDEF")).isFalse();
        assertThat(store.verifyAndConsume(id, "ABCDE")).isFalse();
        assertThat(store.verifyAndConsume(id, null)).isFalse();
    }

    @Test
    void shouldExpireAtFiveMinuteBoundaryAndCleanExpiredEntriesLazily() {
        var clock = new MutableClock(Instant.parse("2026-10-28T00:00:00Z"));
        var store = store(clock, 1);
        String expired = store.issue("ABCDEF", null);

        clock.advance(Duration.ofMinutes(5));

        assertThat(store.verifyAndConsume(expired, "ABCDEF")).isFalse();
        assertThat(store.issue("FGHJKL", null)).isNotBlank();
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void shouldEvictOldestLiveChallengeWhenCapacityIsFull() {
        assertThat(MemberCaptchaStore.MAX_CHALLENGES).isEqualTo(10_000);
        var store = store(1);
        String first = store.issue("ABCDEF", null);

        String second = store.issue("FGHJKL", null);

        assertThat(second).isNotBlank();
        assertThat(store.size()).isEqualTo(1);
        assertThat(store.verifyAndConsume(first, "ABCDEF")).isFalse();
        assertThat(store.verifyAndConsume(second, "FGHJKL")).isTrue();
    }

    @Test
    void shouldRejectChallengeUsedByAnotherPurposeOrIp() {
        var store = store(10);
        String id = store.issue("withdraw", "192.0.2.1", "ABCDEF", null);

        assertThat(store.verifyAndConsume("claim", "192.0.2.1", id, "ABCDEF")).isFalse();

        String second = store.issue("withdraw", "192.0.2.1", "ABCDEF", null);
        assertThat(store.verifyAndConsume("withdraw", "192.0.2.2", second, "ABCDEF")).isFalse();

        String third = store.issue("withdraw", "192.0.2.1", "ABCDEF", null);
        assertThat(store.verifyAndConsume("withdraw", "192.0.2.1", third, "ABCDEF")).isTrue();
    }

    @Test
    void shouldGenerateOpaqueCryptographicIdentifier() {
        var store = new MemberCaptchaStore();

        String identifier = store.issue("ABCDEF", null);

        assertThat(identifier)
            .hasSize(32)
            .matches("[A-Za-z0-9_-]+")
            .isNotEqualTo("ABCDEF");
    }

    @Test
    void shouldInvalidatePreviousChallengeOnRefresh() {
        var store = store(1);
        String previous = store.issue("ABCDEF", null);

        String current = store.issue("FGHJKL", previous);

        assertThat(store.verifyAndConsume(previous, "ABCDEF")).isFalse();
        assertThat(store.verifyAndConsume(current, "FGHJKL")).isTrue();
        assertThat(store.size()).isZero();
    }

    @Test
    void shouldAllowOnlyOneConcurrentVerificationWinner() {
        var store = store(10);
        String id = store.issue("ABCDEF", null);

        Long successes = Flux.range(0, 64)
            .parallel(8)
            .runOn(Schedulers.parallel())
            .map(ignored -> store.verifyAndConsume(id, "abcdef"))
            .sequential()
            .filter(Boolean::booleanValue)
            .count()
            .block();

        assertThat(successes).isEqualTo(1L);
    }

    @Test
    void shouldClearAllChallengesOnShutdown() {
        var store = store(10);
        store.issue("ABCDEF", null);

        store.clear();

        assertThat(store.size()).isZero();
    }

    private static MemberCaptchaStore store(int capacity) {
        return store(new MutableClock(Instant.parse("2026-10-28T00:00:00Z")), capacity);
    }

    private static MemberCaptchaStore store(MutableClock clock, int capacity) {
        var sequence = new AtomicInteger();
        return new MemberCaptchaStore(clock, capacity,
            () -> "challenge-" + sequence.incrementAndGet());
    }
}
