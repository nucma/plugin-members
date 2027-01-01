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
        // 许可随 callable 真正结束才释放：取消 Mono 不会提前归还仍在后台运行的渲染许可（HALO-303）。
        return Mono.defer(() -> Mono.fromCallable(() -> {
                if (!slots.tryAcquire()) {
                    throw new BusyException();
                }
                try {
                    return rendering.call();
                } finally {
                    slots.release();
                }
            })
            .subscribeOn(scheduler));
    }

    public static final class BusyException extends RuntimeException {
    }
}
