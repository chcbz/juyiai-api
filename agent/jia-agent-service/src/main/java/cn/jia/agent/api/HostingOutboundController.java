package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingOutboundExchangeService;
import cn.jia.agent.hosting.HostingRentErrors;
import cn.jia.agent.security.HostingOutboundCredentialFilter;
import cn.jia.core.audit.AccessLogContext;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.filter.RequestIdFilter;
import cn.jia.core.interceptor.AsyncWaitTime;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import java.util.Map;
import java.util.Set;

@RestController
@ConditionalOnProperty(name = "agent.hosting-outbound.enabled", havingValue = "true")
public final class HostingOutboundController {
    private final HostingOutboundExchangeService service;
    public HostingOutboundController(HostingOutboundExchangeService service) { this.service = service; }
    @PostMapping(value = HostingOutboundExchangeService.PATH, consumes = "application/json", produces = "application/json")
    public Object exchange(
            @RequestBody JsonRequest<Map<String, Object>> envelope, HttpServletRequest servlet) {
        var data = envelope == null ? null : envelope.data();
        if (data == null || !data.keySet().containsAll(Set.of("authorizationId", "hostId", "runtimeInstanceId", "result")))
            throw new IllegalArgumentException("Invalid hosting exchange");
        Map<String, Object> result = null;
        if (data.get("result") != null) {
            if (!(data.get("result") instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String)))
                throw new IllegalArgumentException("Invalid hosting result");
            @SuppressWarnings("unchecked") var typed = (Map<String, Object>) map; result = typed;
        }
        var request = new HostingOutboundExchangeService.Request(text(data, "authorizationId"), text(data, "hostId"), text(data, "runtimeInstanceId"), result);
        boolean wait = result == null && servlet.isAsyncSupported() && "wait=15".equals(servlet.getHeader("Prefer"));
        long before = wait ? service.wakeups().snapshot() : 0;
        var checked = service.checkedExchange(HostingOutboundCredentialFilter.credential(servlet), request, System.currentTimeMillis());
        var response = JsonResult.success(checked.reply());
        response.setRequestId(envelope.requestId());
        var builder = ResponseEntity.ok().header("Cache-Control", "private, no-store")
                .header(RequestIdFilter.HEADER_NAME, envelope.requestId());
        if (checked.idleGrant() == null) return builder.body(response);
        AccessLogContext.skipIfSuccessful(servlet);
        if (!wait) return builder.body(response);
        // Never retain a credential or perform SQL in a completion callback.
        // The empty response only tells the client to check again with fresh authorization.
        var empty = builder.header("Preference-Applied", "wait=15").body(response);
        long timeoutMs = 15000L;
        var deferred = new DeferredResult<ResponseEntity<JsonResult<HostingOutboundExchangeService.Reply>>>(timeoutMs, empty);
        var idle = AsyncWaitTime.start(servlet, timeoutMs);
        var cancel = service.wakeups().subscribe(before, checked.idleGrant(), () -> {
            idle.finish();
            deferred.setResult(empty);
        });
        if (cancel == null) return ResponseEntity.ok().header("Cache-Control", "private, no-store")
                .header(RequestIdFilter.HEADER_NAME, envelope.requestId()).body(response);
        deferred.onCompletion(cancel);
        deferred.onTimeout(() -> { idle.finish(); cancel.run(); });
        deferred.onError(error -> cancel.run());
        return deferred;
    }
    @org.springframework.web.bind.annotation.GetMapping(HostingOutboundExchangeService.DIRECTORY_PATH)
    public ResponseEntity<JsonResult<HostingOutboundExchangeService.Directory>> directory(HttpServletRequest servlet) {
        var page=HostingHostQuery.parse(servlet);
        var response=JsonResult.success(service.directory(HostingOutboundCredentialFilter.credential(servlet),page.cursor(),page.pageSize()));
        response.setRequestId(RequestIdFilter.current(servlet));
        return ResponseEntity.ok().header("Cache-Control","private, no-store").body(response);
    }
    private static String text(Map<String, Object> map, String field) {
        if (!(map.get(field) instanceof String value)) throw new IllegalArgumentException("Invalid hosting exchange"); return value;
    }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<JsonResult<Void>> failure(RuntimeException error, HttpServletRequest request) {
        var response = HostingRentErrors.response(error instanceof org.springframework.http.converter.HttpMessageNotReadableException
                ? new IllegalArgumentException("Invalid hosting envelope") : error); response.getBody().setRequestId(RequestIdFilter.current(request));
        return ResponseEntity.status(response.getStatusCode()).header("Cache-Control", "private, no-store")
                .header(RequestIdFilter.HEADER_NAME, response.getBody().getRequestId()).body(response.getBody());
    }
}
