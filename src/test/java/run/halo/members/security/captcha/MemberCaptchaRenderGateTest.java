package run.halo.members.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

class MemberCaptchaRenderGateTest {

    @Test
    void shouldRunAtMostFourDrawingsAndRejectExcessImmediately() throws Exception {
        var gate = new MemberCaptchaRenderGate(4, Schedulers.boundedElastic());
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var maximum = new AtomicInteger();

        var running = Flux.range(0, 4)
            .flatMap(ignored -> gate.execute(() -> {
                int current = active.incrementAndGet();
                maximum.accumulateAndGet(current, Math::max);
                entered.countDown();
                release.await();
                active.decrementAndGet();
                return true;
            }))
            .subscribe();

        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> gate.execute(() -> true).block(Duration.ofMillis(250)))
            .isInstanceOf(MemberCaptchaRenderGate.BusyException.class);

        release.countDown();
        running.dispose();
        assertThat(maximum).hasValue(4);
    }

    @Test
    void shouldReleaseSlotWhenDownstreamCancelsAfterAcquire() throws Exception {
        var gate = new MemberCaptchaRenderGate(1, Schedulers.boundedElastic());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var subscription = gate.execute(() -> {
            entered.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return "late";
        }).subscribe();

        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        subscription.dispose();
        release.countDown();
        // 首领取消后许可必须归还，后续图形码渲染不再被永久阻塞（HALO-088）
        assertThat(gate.execute(() -> "ok").block(Duration.ofSeconds(2))).isEqualTo("ok");
    }

    @Test
    void shouldReleaseSlotAfterRenderingFailure() {
        var gate = new MemberCaptchaRenderGate(1, Schedulers.immediate());

        assertThatThrownBy(() -> gate.execute(() -> {
            throw new IllegalStateException("render failed");
        }).block()).isInstanceOf(IllegalStateException.class);
        assertThat(gate.execute(() -> "ok").block()).isEqualTo("ok");
    }
}
