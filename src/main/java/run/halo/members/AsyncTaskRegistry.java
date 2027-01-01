package run.halo.members;

import java.util.concurrent.ConcurrentHashMap;

import reactor.core.Disposable;

/**
 * 记录在途异步订阅（站内通知订阅注册、通知投递等），插件停用时统一取消，
 * 防止停用后仍有异步回调继续发信或写统计（HALO-073/158）。
 */
public final class AsyncTaskRegistry {

    private static final ConcurrentHashMap<Disposable, Boolean> ACTIVE = new ConcurrentHashMap<>();

    private AsyncTaskRegistry() {
    }

    /** 注册一个在途订阅；已取消的订阅不会保留。 */
    public static void track(Disposable disposable) {
        ACTIVE.keySet().removeIf(Disposable::isDisposed);
        if (disposable == null || disposable.isDisposed()) {
            return;
        }
        ACTIVE.put(disposable, Boolean.TRUE);
    }

    /** 取消所有在途订阅（幂等，可重复调用）。 */
    public static void cancelAll() {
        ACTIVE.keySet().removeIf(disposable -> {
            try {
                disposable.dispose();
            } catch (RuntimeException ignored) {
                // 清理不阻断停用流程
            }
            return true;
        });
    }

    /** 当前在途订阅数，供单测验证停用后归零。 */
    public static int activeCount() {
        ACTIVE.keySet().removeIf(Disposable::isDisposed);
        return ACTIVE.size();
    }
}
