package cn.jia.core.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One explicit server-side long wait. Neither request headers nor total async
 * duration are evidence of idle time. Keep the raw HTTP timer unchanged. */
public final class AsyncWaitTime {
    private static final String ATTRIBUTE = AsyncWaitTime.class.getName();
    private final long started = System.nanoTime();
    private final long limit;
    private final AtomicLong elapsed = new AtomicLong(-1);

    private AsyncWaitTime(long timeoutMs) { limit = TimeUnit.MILLISECONDS.toNanos(timeoutMs); }

    public static AsyncWaitTime start(HttpServletRequest request, long timeoutMs) {
        var wait = new AsyncWaitTime(timeoutMs);
        request.setAttribute(ATTRIBUTE, wait);
        return wait;
    }

    public void finish() {
        elapsed.compareAndSet(-1, Math.min(limit, System.nanoTime() - started));
    }

    public static long activeNanos(HttpServletRequest request, long total) {
        return request.getAttribute(ATTRIBUTE) instanceof AsyncWaitTime wait
                ? Math.max(0, total - Math.max(0, wait.elapsed.get())) : total;
    }
}
