package run.halo.members.security.captcha;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import run.halo.members.utils.RequestUtils;

/**
 * Caps how many challenge images a single client IP may ask for per minute.
 *
 * @author Sky
 * @since 1.5.0
 */
@Component
public class MemberCaptchaGenerationLimiter {

    private static final int MAX_IMAGES_PER_WINDOW = 10;
    /** 全站每分钟发码总量上限：单 IP 虽被 10 张/分卡住，海量 IP 仍可把发码与渲染打满。 */
    /** 全站每分钟发码总量必须 ≤ 挑战存储容量，否则请求仍能灌满存储挤掉合法挑战（HALO-060）。 */
    static final int MAX_GLOBAL_IMAGES_PER_WINDOW = 9_000;
    static final int MAX_TRACKED_IPS = 10_000;
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final Map<String, Window> windows = new HashMap<>();
    private Window globalWindow;
    private final Clock clock;
    private final int capacity;

    public MemberCaptchaGenerationLimiter() {
        this(Clock.systemUTC(), MAX_TRACKED_IPS);
    }

    MemberCaptchaGenerationLimiter(Clock clock, int capacity) {
        this.clock = clock;
        this.capacity = capacity;
    }

    public synchronized Admission admit(ServerRequest request) {
        return admit(RequestUtils.getClientIP(request));
    }

    synchronized Admission admit(String remoteAddress) {
        Instant now = clock.instant();
        Window current = windows.get(remoteAddress);
        if (current != null && !now.isBefore(current.startedAt().plus(WINDOW))) {
            windows.remove(remoteAddress);
            current = null;
        }
        if (current == null) {
            makeRoom(now);
            windows.put(remoteAddress, new Window(now, 1));
            return Admission.allowedAdmission(now);
        }
        if (current.count() < MAX_IMAGES_PER_WINDOW) {
            windows.put(remoteAddress, new Window(current.startedAt(), current.count() + 1));
            return Admission.allowedAdmission(current.startedAt());
        }
        Duration remaining = Duration.between(now, current.startedAt().plus(WINDOW));
        long retryAfter = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        return Admission.rejected(Math.max(1, retryAfter), current.startedAt());
    }

    /** 全站发码速率：超过 MAX_GLOBAL_IMAGES_PER_WINDOW 后统一限流。 */
    public synchronized Admission admitGlobal() {
        Instant now = clock.instant();
        if (globalWindow != null && !now.isBefore(globalWindow.startedAt().plus(WINDOW))) {
            globalWindow = null;
        }
        if (globalWindow == null) {
            globalWindow = new Window(now, 1);
            return Admission.allowedAdmission(now);
        }
        if (globalWindow.count() < MAX_GLOBAL_IMAGES_PER_WINDOW) {
            globalWindow = new Window(globalWindow.startedAt(), globalWindow.count() + 1);
            return Admission.allowedAdmission(globalWindow.startedAt());
        }
        Duration remaining = Duration.between(now, globalWindow.startedAt().plus(WINDOW));
        long retryAfter = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        return Admission.rejected(Math.max(1, retryAfter), globalWindow.startedAt());
    }

    /** 渲染失败/全局限流时退还本次预扣额度；仅在同一窗口才退，避免跨窗口退错额度（HALO-303）。 */
    synchronized void refund(String remoteAddress, Instant windowStart) {
        Window current = windows.get(remoteAddress);
        if (current == null || current.count() <= 0 || !current.startedAt().equals(windowStart)) {
            return;
        }
        if (current.count() == 1) {
            windows.remove(remoteAddress);
        } else {
            windows.put(remoteAddress, new Window(current.startedAt(), current.count() - 1));
        }
    }

    synchronized void refundGlobal(Instant windowStart) {
        if (globalWindow == null || globalWindow.count() <= 0
            || !globalWindow.startedAt().equals(windowStart)) {
            return;
        }
        if (globalWindow.count() == 1) {
            globalWindow = null;
        } else {
            globalWindow = new Window(globalWindow.startedAt(), globalWindow.count() - 1);
        }
    }

    synchronized int trackedIpCount() {
        return windows.size();
    }

    synchronized boolean isTracked(String address) {
        return windows.containsKey(address);
    }

    private void makeRoom(Instant now) {
        if (windows.size() < capacity) {
            return;
        }
        windows.entrySet()
            .removeIf(entry -> !now.isBefore(entry.getValue().startedAt().plus(WINDOW)));
        if (windows.size() < capacity) {
            return;
        }
        windows.entrySet().stream()
            .min(Comparator.comparing(entry -> entry.getValue().startedAt()))
            .ifPresent(entry -> windows.remove(entry.getKey()));
    }

    private record Window(Instant startedAt, int count) {
    }

    public record Admission(boolean allowed, long retryAfterSeconds, Instant windowStart) {

        private static Admission allowedAdmission(Instant windowStart) {
            return new Admission(true, 0, windowStart);
        }

        private static Admission rejected(long retryAfterSeconds, Instant windowStart) {
            return new Admission(false, retryAfterSeconds, windowStart);
        }
    }
}
