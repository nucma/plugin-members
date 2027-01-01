package run.halo.members.security.captcha;

import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Keeps Java2D rendering off the event loop and bounded so a flood of challenge requests
 * cannot exhaust the plugin process.
 *
 * @author Sky
 * @since 1.5.0
 */
@Component
public class MemberCaptchaRenderGate {

    private static final int MAX_CONCURRENT_RENDERINGS = 4;

    private final Semaphore slots;
    private final Scheduler scheduler;

    public MemberCaptchaRenderGate() {
        this(MAX_CONCURRENT_RENDERINGS, Schedulers.boundedElastic());
    }

    MemberCaptchaRenderGate(int slots, Scheduler scheduler) {
        this.slots = new Semaphore(slots);
        this.scheduler = scheduler;
    }

    public <T> Mono<T> execute(Callable<T> rendering) {
        return Mono.defer(() -> {
            // 许可获取放进可取消的 Mono 链内：避免 tryAcquire 成功后、下游订阅前取消导致许可永久泄漏（HALO-088）。
            var acquired = new java.util.concurrent.atomic.AtomicBoolean(false);
            return Mono.fromCallable(() -> {
                    if (!slots.tryAcquire()) {
                        throw new BusyException();
                    }
                    acquired.set(true);
                    return rendering.call();
                })
                .subscribeOn(scheduler)
                .doFinally(signalType -> {
                    if (acquired.get()) {
                        slots.release();
                    }
                });
        });
    }

    public static final class BusyException extends RuntimeException {
    }
}
