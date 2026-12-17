package cn.jia.core.audit;

import jakarta.servlet.http.HttpServletRequest;

/** Server-only hint for optional URI telemetry. Never suppresses domain audits. */
public final class AccessLogContext {
    private static final String KEY = AccessLogContext.class.getName();
    private static final Object IDLE = new Object();
    private AccessLogContext() {}

    public static void skipIfSuccessful(HttpServletRequest request) {
        request.setAttribute(KEY, IDLE);
    }

    public static boolean skipRequested(HttpServletRequest request) {
        return request.getAttribute(KEY) == IDLE;
    }
}
