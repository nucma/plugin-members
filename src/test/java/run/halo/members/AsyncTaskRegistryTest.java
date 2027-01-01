package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class AsyncTaskRegistryTest {

    @Test
    void cancelAllDisposesAndIsIdempotent() {
        AsyncTaskRegistry.cancelAll();
        assertEquals(0, AsyncTaskRegistry.activeCount());

        var subscription1 = Mono.<String>never().subscribe();
        var subscription2 = Mono.<String>never().subscribe();
        AsyncTaskRegistry.track(subscription1);
        AsyncTaskRegistry.track(subscription2);
        AsyncTaskRegistry.track(null);
        assertEquals(2, AsyncTaskRegistry.activeCount());

        AsyncTaskRegistry.cancelAll();
        assertTrue(subscription1.isDisposed());
        assertTrue(subscription2.isDisposed());
        assertEquals(0, AsyncTaskRegistry.activeCount());

        // 重复调用不抛错
        AsyncTaskRegistry.cancelAll();
        assertEquals(0, AsyncTaskRegistry.activeCount());
    }
}
