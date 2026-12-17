package cn.jia.base.filter;

import cn.jia.base.entity.LogEntity;
import cn.jia.base.service.LogService;
import cn.jia.core.audit.AccessLogContext;
import cn.jia.core.audit.AuditAdmissionException;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.atomic.AtomicBoolean;
import cn.jia.core.audit.AuditDispatcher;
import cn.jia.core.common.EsRequestWrapper;
import cn.jia.core.util.HttpUtil;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** Captures a sanitized access-attempt audit without making ordinary request availability depend on it. */
public class UriAccessLogFilter implements Filter {
    private static final Logger log = LoggerFactory.getLogger(UriAccessLogFilter.class);

    private final LogService logService;
    private final AuditDispatcher auditDispatcher;
    private final AtomicLong rejectedAuditCount = new AtomicLong();
    private String[] exclusions;

    public UriAccessLogFilter(LogService logService, AuditDispatcher auditDispatcher) {
        this.logService = Objects.requireNonNull(logService, "logService");
        this.auditDispatcher = Objects.requireNonNull(auditDispatcher, "auditDispatcher");
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain filterChain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpRequest)) {
            filterChain.doFilter(request, response);
            return;
        }
        String requestUri = httpRequest.getRequestURI().toLowerCase();
        if (HttpUtil.matchUrlPatterns(requestUri, exclusions)) {
            filterChain.doFilter(request, response);
            return;
        }

        EsRequestWrapper requestWrapper = new EsRequestWrapper(httpRequest);
        LogEntity sanitizedAudit = logService.captureLog(requestWrapper);
        try {
            filterChain.doFilter(requestWrapper, response);
        } catch (IOException | ServletException | RuntimeException | Error failure) {
            dispatch(sanitizedAudit);
            throw failure;
        }
        if (!AccessLogContext.skipRequested(httpRequest) || !(response instanceof HttpServletResponse http)) {
            dispatch(sanitizedAudit);
        } else if (httpRequest.isAsyncStarted()) {
            // Only opt-in requests need a completion listener. An ordinary SSE
            // stream must still be audited without waiting for disconnect.
            var listener = new AsyncListener() {
                private final AtomicBoolean done = new AtomicBoolean();
                private void record() {
                    if (done.compareAndSet(false, true)) dispatch(sanitizedAudit);
                }
                @Override public void onComplete(AsyncEvent event) { if (!successful(http)) record(); }
                @Override public void onError(AsyncEvent event) { record(); }
                // A long wait may time out normally and dispatch a 200 response.
                @Override public void onTimeout(AsyncEvent event) { /* final status decides */ }
                @Override public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
            };
            try { httpRequest.getAsyncContext().addListener(listener); }
            catch (IllegalStateException alreadyDispatched) { listener.record(); }
        } else if (!successful(http)) {
            dispatch(sanitizedAudit);
        }
    }

    private static boolean successful(HttpServletResponse response) {
        return response.getStatus() >= 200 && response.getStatus() < 300;
    }

    private void dispatch(LogEntity sanitizedAudit) {
        try {
            auditDispatcher.dispatch(() -> logService.persistLog(sanitizedAudit));
        } catch (AuditAdmissionException rejected) {
            // Access telemetry is not a transaction/ACL/settlement audit. A full or closed
            // in-memory queue must not turn every normal request into a container ERROR dispatch.
            long rejectedCount = rejectedAuditCount.incrementAndGet();
            if (isPowerOfTwo(rejectedCount)) {
                log.warn("Access audit admission unavailable; continuing request without this telemetry, total_rejected={}",
                        rejectedCount);
            }
        }
    }

    private static boolean isPowerOfTwo(long value) {
        return value > 0 && (value & (value - 1)) == 0;
    }

    @Override
    public void init(FilterConfig filterConfig) {
        String exclusionsParam = filterConfig.getInitParameter("exclusions");
        if (exclusionsParam != null) {
            exclusions = exclusionsParam.split(",");
        }
    }
}
