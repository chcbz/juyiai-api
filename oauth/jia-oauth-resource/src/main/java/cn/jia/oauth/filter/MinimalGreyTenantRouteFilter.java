package cn.jia.oauth.filter;

import cn.jia.core.context.EsContextHolder;
import cn.jia.core.security.TenantClaimPolicy;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

/** Fail-closed HTTP surface for the explicitly enabled fixed non-legacy tenant. */
public final class MinimalGreyTenantRouteFilter implements Filter {
    private static final Pattern AGENT_ID = Pattern.compile("(?:agt_[0-9a-f]{32}|builtin-songjiang)");
    private static final Pattern PERSONA_BIND = Pattern.compile("/agent/personas/[^/]{1,100}/bind");
    private static final Pattern INSTALLATION = Pattern.compile("/agent/runtime/v1/installations/[^/]{1,100}(?:/revoke)?");
    private static final Pattern RUNTIME_ACK = Pattern.compile("/agent/runtime/v1/commands/[^/]{1,100}/acks");
    private static final Set<String> CHAT_GET = Set.of("/chat/capabilities", "/chat/conversation/content",
            "/chat/conversation/events", "/chat/conversation/messages");
    private static final Set<String> CHAT_POST = Set.of("/chat/stream", "/chat/stop_stream",
            "/chat/conversation/list", "/chat/conversation/update");

    private static final String EXECUTION_ID = "[A-Za-z0-9][A-Za-z0-9._:-]{0,99}";
    private static final Pattern EXECUTION_POST = Pattern.compile("/internal/agent/executions/" + EXECUTION_ID
            + "/runs/" + EXECUTION_ID + "/(?:lease(?:/renew)?|inputs|activity|resume|usage|failure|result-commits/"
            + EXECUTION_ID + ")");

    private final boolean enabled;
    private final String fixedTenantId;

    private final String greyClient;

    public MinimalGreyTenantRouteFilter(boolean enabled, String fixedTenantId, String greyClient) {
        this.greyClient = greyClient;
        this.enabled = enabled;
        this.fixedTenantId = enabled ? TenantClaimPolicy.exact(fixedTenantId) : null;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!enabled || !(request instanceof HttpServletRequest http)) {
            chain.doFilter(request, response);
            return;
        }
        String path = http.getRequestURI().substring(http.getContextPath().length());
        if (publicInfrastructureAllowed(http.getMethod(), path)
                || runtimeBootstrapAllowed(http.getMethod(), path)
                || fixedTenantId.equals(EsContextHolder.getContext().getTenantId())
                && (allowed(http.getMethod(), path) || greyReadAllowed(http, path) || runtimeExecutionAllowed(http, path))) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletResponse denied = (HttpServletResponse) response;
        denied.setStatus(HttpServletResponse.SC_FORBIDDEN);
        denied.setCharacterEncoding(StandardCharsets.UTF_8.name());
        denied.setContentType("application/json");
        denied.setHeader("Cache-Control", "private, no-store");
        denied.getWriter().write("{\"code\":\"FIXED_TENANT_ROUTE_UNSUPPORTED\",\"msg\":\"Route is not enabled for the minimal tenant\"}");
    }

    private boolean greyReadAllowed(HttpServletRequest http, String path) {
        if (greyClient == null || greyClient.isBlank() || !"GET".equals(http.getMethod())
                || !greyClient.equals(EsContextHolder.getContext().getClientId())) return false;
        if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)
                || !jwt.isAuthenticated() || !fixedTenantId.equals(jwt.getToken().getClaims().get("tenant_id"))
                || !greyClient.equals(jwt.getToken().getClaims().get("client_id"))) return false;
        return "/agent/hall/overview".equals(path)
                || path.matches("/agent/conversations/[1-9][0-9]{0,18}/file-links");
    }

    private boolean runtimeExecutionAllowed(HttpServletRequest http, String path) {
        if (greyClient == null || greyClient.isBlank()
                || !greyClient.equals(EsContextHolder.getContext().getClientId())) return false;
        if (http.getQueryString() != null || http.getHeader("Origin") != null) return false;
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof JwtAuthenticationToken
                || auth.getAuthorities().stream().noneMatch(a -> "AGENT_RUNTIME_NARROW".equals(a.getAuthority()))) {
            return false;
        }
        return "GET".equals(http.getMethod()) && "/internal/agent/executions/commands".equals(path)
                || "POST".equals(http.getMethod()) && EXECUTION_POST.matcher(path).matches();
    }

    static boolean publicInfrastructureAllowed(String method, String path) {
        if ("OPTIONS".equals(method)) return true;
        if ("POST".equals(method) && "/login".equals(path)) return true;
        if ("GET".equals(method) && ("/login/index.html".equals(path)
                || path.matches("/login/(?:css|fonts|image|js)/[^?]+"))) return true;
        if (path.startsWith("/oauth2/") || path.startsWith("/.well-known/")) return true;
        if (("GET".equals(method) || "POST".equals(method)) && "/oauth/confirm_access".equals(path)) return true;
        return "GET".equals(method) && ("/favicon.ico".equals(path) || "/error".equals(path)
                || "/actuator/health".equals(path) || path.startsWith("/actuator/health/"));
    }

    static boolean runtimeBootstrapAllowed(String method, String path) {
        return "POST".equals(method) && Set.of("/agent/runtime/v1/enroll",
                "/agent/runtime/v1/session", "/agent/runtime/v1/heartbeat").contains(path);
    }

    // Only file CRUD/read routes whose HTTP -> DAO -> storage scope is tenant-aware.
    // Execution, links, runtime file grants and paid/provider routes remain separate.
    static boolean personalWorkspaceFilesAllowed(String method, String path) {
        String base = "/agent/personal-workspace";
        if (("GET".equals(method) || "POST".equals(method)) && (base + "/files").equals(path)) return true;
        String file = base + "/files/[^/]{1,100}";
        if (("GET".equals(method) || "PATCH".equals(method)) && path.matches(file)) return true;
        if (("GET".equals(method) || "POST".equals(method)) && path.matches(file + "/versions")) return true;
        if ("POST".equals(method) && path.matches(file + "/(?:trash|restore)")) return true;
        return "GET".equals(method) && (path.matches(file + "/usage")
                || path.matches(file + "/versions/[1-9][0-9]*/(?:content|preview(?:/parts/[^/]{1,100})?)")
                || path.matches(base + "/operations/[^/]{1,100}"));
    }

    static boolean allowed(String method, String path) {
        if ("GET".equals(method) && Set.of("/resource", "/user/my").contains(path)) return true;
        if (personalWorkspaceFilesAllowed(method, path)) return true;
        if ("GET".equals(method) && Set.of("/agent/map", "/agent/capabilities", "/agent/personas/catalog").contains(path)) return true;
        if ("POST".equals(method) && "/agent/roster".equals(path)) return true;
        if ("POST".equals(method) && PERSONA_BIND.matcher(path).matches()) return true;
        if (("GET".equals(method) || "PUT".equals(method)) && path.startsWith("/agent/")) {
            String tail = path.substring("/agent/".length());
            if ("PUT".equals(method) && tail.endsWith("/status")) tail = tail.substring(0, tail.length() - 7);
            if (AGENT_ID.matcher(tail).matches()) return true;
        }
        if ("POST".equals(method) && "/agent/runtime/v1/installations".equals(path)) return true;
        if (("GET".equals(method) || "POST".equals(method)) && INSTALLATION.matcher(path).matches()) return true;
        if ("POST".equals(method) && RUNTIME_ACK.matcher(path).matches()) return true;
        if ("GET".equals(method) && "/ws/agent/channel".equals(path)) return true;
        if ("DELETE".equals(method) && "/chat/conversation/delete".equals(path)) return true;
        if ("GET".equals(method) && (CHAT_GET.contains(path) || path.matches("/chat/(?:requests|turns)/[^/]{1,100}"))) return true;
        if ("POST".equals(method) && (CHAT_POST.contains(path)
                || path.matches("/chat/(?:requests|turns)/[^/]{1,100}/cancel"))) return true;
        return false;
    }
}
