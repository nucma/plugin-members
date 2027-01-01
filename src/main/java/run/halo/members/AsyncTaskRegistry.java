package run.halo.members;

import java.util.concurrent.ConcurrentHashMap;

import reactor.core.Disposable;

/**
 * 记录在途异步订阅（站内通知订阅注册、通知投递等），插件停用时统一取消，
 * 防止停用后仍有异步回调继续发信或写统计（HALO-073/158）。
 */
public final class AsyncTaskRegistry {

    private static final ConcurrentHashMap<Disposable, Boolean> ACTIVE = new ConcurrentHashMap<>();

    /** track / cancelAll / reopen 共用一把锁，杜绝停用与登记并发时漏 dispose（HALO-073）。 */
    private static final Object LOCK = new Object();

    /** 插件停用后拒绝一切新登记，杜绝停用后仍有异步回调继续发信或写统计（HALO-073）。 */
    private static volatile boolean closed = false;

    private AsyncTaskRegistry() {
    }

    /** 注册一个在途订阅；已取消或插件已停用时直接 dispose 且不保留。 */
    public static void track(Disposable disposable) {
        synchronized (LOCK) {
            if (closed) {
                if (disposable != null) {
                    disposable.dispose();
                }
                return;
            }
            ACTIVE.keySet().removeIf(Disposable::isDisposed);
            if (disposable == null || disposable.isDisposed()) {
                return;
            }
            ACTIVE.put(disposable, Boolean.TRUE);
        }
    }

    /** 取消所有在途订阅并关闭登记闸（幂等，可重复调用）。 */
    public static void cancelAll() {
        synchronized (LOCK) {
            closed = true;
            ACTIVE.keySet().removeIf(disposable -> {
                try {
                    disposable.dispose();
                } catch (RuntimeException ignored) {
                    // 清理不阻断停用流程
                }
                return true;
            });
        }
    }

    /** 当前在途订阅数，供单测验证停用后归零。 */
    public static int activeCount() {
        ACTIVE.keySet().removeIf(Disposable::isDisposed);
        return ACTIVE.size();
    }

    /** 仅供测试与插件重新启用时重置关闭闸。 */
    public static void reopen() {
        synchronized (LOCK) {
            closed = false;
        }
    }
}
