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
    private final Set<String> teamCanaries;
    private final Set<String> policyAgents;
    private final boolean teamSupply;
    private final boolean ordinaryTasks;
    private final boolean ordinaryQuotes;
    private static final Pattern ORDINARY_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern ORDINARY_DETAIL = Pattern.compile("/agent/tasks/" + ORDINARY_ID.pattern());
    private static final Pattern ORDINARY_RECOMMEND = Pattern.compile(ORDINARY_DETAIL.pattern() + "/recommend");
    private static final Pattern ORDINARY_QUOTES = Pattern.compile(ORDINARY_DETAIL.pattern() + "/quotes");
    private static final Pattern ORDINARY_EDIT = Pattern.compile(ORDINARY_DETAIL.pattern() + "/requirements/edit");
    private static final Pattern ORDINARY_FILES = Pattern.compile(ORDINARY_DETAIL.pattern() + "/file-links");
    private static final Pattern DRAFT = Pattern.compile("/agent/hall/drafts/hdr_[0-9a-f]{32}(/submit|/discard)?");
    private static final String OPAQUE_AGENT = "agt_[0-9a-f]{32}";
    private static final Pattern TEAM_POLICY = Pattern.compile("/agent/("+OPAQUE_AGENT+")/external-service-policy(/request)?");
    private static final Pattern TEAM_OFFERS = Pattern.compile("/agent/("+OPAQUE_AGENT+")/team-supply");
    private static final Pattern TEAM_SUPPLY = Pattern.compile("/agent/("+OPAQUE_AGENT+")/team-supply/([A-Za-z0-9][A-Za-z0-9_-]{0,99})(/request)?");
    private static final Pattern TEAM_DETAIL = Pattern.compile("/agent/tasks/("+EXECUTION_ID+")");
    private static final Pattern TEAM_TASK = Pattern.compile("/agent/tasks/("+EXECUTION_ID+")/(.+)");
    private static final Pattern TEAM_NATIVE_POST = Pattern.compile("/internal/agent/executions/"+EXECUTION_ID+"/runs/"+EXECUTION_ID
            +"/(?:team/(?:context|admission|consume|receipt)|(?:inputs|outputs)/"+EXECUTION_ID+"/content)");

    public MinimalGreyTenantRouteFilter(boolean enabled, String fixedTenantId, String greyClient) {
        this(enabled,fixedTenantId,greyClient,Set.of());
    }

    public MinimalGreyTenantRouteFilter(boolean enabled,String fixedTenantId,String greyClient,Set<String> teamCanaries) {
        this(enabled,fixedTenantId,greyClient,teamCanaries,Set.of());
    }

    public MinimalGreyTenantRouteFilter(boolean enabled,String fixedTenantId,String greyClient,Set<String> teamCanaries,
                                        Set<String> policyAgents) {
        this(enabled,fixedTenantId,greyClient,teamCanaries,policyAgents,false);
    }

    public MinimalGreyTenantRouteFilter(boolean enabled,String fixedTenantId,String greyClient,Set<String> teamCanaries,
                                        Set<String> policyAgents,boolean teamSupply) {
        this(enabled, fixedTenantId, greyClient, teamCanaries, policyAgents, teamSupply, false);
    }

    public MinimalGreyTenantRouteFilter(boolean enabled, String fixedTenantId, String greyClient,
                                        Set<String> teamCanaries, Set<String> policyAgents,
                                        boolean teamSupply, boolean ordinaryTasks) {
        this(enabled, fixedTenantId, greyClient, teamCanaries, policyAgents, teamSupply, ordinaryTasks, false);
    }

    public MinimalGreyTenantRouteFilter(boolean enabled, String fixedTenantId, String greyClient,
                                        Set<String> teamCanaries, Set<String> policyAgents,
                                        boolean teamSupply, boolean ordinaryTasks, boolean ordinaryQuotes) {
        this.ordinaryTasks = ordinaryTasks;
        this.ordinaryQuotes = ordinaryQuotes;
        this.teamSupply=teamSupply;
        this.policyAgents=Set.copyOf(policyAgents);
        if (this.policyAgents.stream().anyMatch(id -> !id.matches(OPAQUE_AGENT))) throw new IllegalArgumentException("Invalid policy canary");
        this.teamCanaries=Set.copyOf(teamCanaries);
        if (this.teamCanaries.stream().anyMatch(id -> !id.matches(EXECUTION_ID))) throw new IllegalArgumentException("Invalid team canary");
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
                && (allowed(http.getMethod(), path) || teamRoute(http, path) || greyBrowserAllowed(http, path) || runtimeExecutionAllowed(http, path))) {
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

    // Only explicitly admitted synthetic tasks. Never allow arbitrary /tasks or a general file-transfer surface.
    private boolean teamRoute(HttpServletRequest http, String path) {
        if (teamCanaries.isEmpty() || greyClient==null || greyClient.isBlank()
                || !greyClient.equals(EsContextHolder.getContext().getClientId())) return false;
        if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)
                || !jwt.isAuthenticated() || !fixedTenantId.equals(jwt.getToken().getClaims().get("tenant_id"))
                || !greyClient.equals(jwt.getToken().getClaims().get("client_id"))) return false;
        boolean get="GET".equals(http.getMethod()),post="POST".equals(http.getMethod());
        // Task opt-in alone never enables provider administration. This is the existing owner-only
        // policy API, not a task action. The controller also checks the exact forwarded target.
        var policy=TEAM_POLICY.matcher(path);
        if (policy.matches()) {
            String agent=policy.group(1);
            if (!policyAgents.contains(agent) || http.getQueryString()!=null || http.getHeader("Team-Protocol")!=null
                    || !(get || "PUT".equals(http.getMethod()) && policy.group(2)==null)) return false;
            http.setAttribute("cyf.team.grey.policyAgent",agent);
            return true;
        }
        var offers=TEAM_OFFERS.matcher(path);
        if (teamSupply && offers.matches()) {
            String agent=offers.group(1);
            if (!get || !policyAgents.contains(agent) || http.getQueryString()!=null || http.getHeader("Team-Protocol")!=null) return false;
            http.setAttribute("cyf.team.grey.supplyAgent",agent);
            return true;
        }
        var supply=TEAM_SUPPLY.matcher(path);
        if (teamSupply && supply.matches()) {
            String agent=supply.group(1);
            if (!policyAgents.contains(agent) || http.getQueryString()!=null || http.getHeader("Team-Protocol")!=null
                    || !(get || "PUT".equals(http.getMethod()) && supply.group(3)==null)) return false;
            http.setAttribute("cyf.team.grey.supplyAgent",agent);
            http.setAttribute("cyf.team.grey.supplyApproval",supply.group(2));
            return true;
        }
        var detail=TEAM_DETAIL.matcher(path);
        if (get && http.getQueryString()==null && detail.matches() && teamCanaries.contains(detail.group(1))
                && !Set.of("search","status-counts","creation-operations").contains(detail.group(1))) {
            // The overview opens this read without a team protocol. No legacy identity fallback.
            http.setAttribute("cyf.team.grey.allowedTasks",teamCanaries);
            return true;
        }
        var m=TEAM_TASK.matcher(path);
        boolean task=m.matches() && teamCanaries.contains(m.group(1));
        if (task && get && "events".equals(m.group(2))) return true;
        if (!java.util.Collections.list(http.getHeaders("Team-Protocol")).equals(java.util.List.of("team-2"))
                || http.getQueryString()!=null) return false;
        if (!task) {
            if (!(get && path.matches("/chat/conversations/[1-9][0-9]{0,18}/team-revisions/request")
                    || post && path.matches("/chat/conversations/[1-9][0-9]{0,18}/team-revisions"))) return false;
            // The conversation controller can check the resolved task; never infer it from posted JSON.
            http.setAttribute("cyf.team.grey.allowedTasks",teamCanaries);
            return true;
        }
        // Shared owner endpoints must not fall through to legacy single-task writes.
        http.setAttribute("cyf.team.grey.allowedTasks",teamCanaries);
        String op=m.group(2);
        if (get) return Set.of("team","team/options","team/operations/request","delivery-review-context").contains(op)
                || op.matches("team/deliveries/"+EXECUTION_ID+"/results")
                || op.matches("(?:team/mandates|delivery-review-operations)/"+EXECUTION_ID);
        return post && (Set.of("cancel","delivery-review-operations","team/previews","team/confirmations","team/answers",
                "team/controls","team/mandates","team/mandate-previews","team/replacement-previews","team/replacement-confirmations").contains(op)
                || op.matches("team/mandates/"+EXECUTION_ID+"/revocations"));
    }

    private boolean greyBrowserAllowed(HttpServletRequest http, String path) {
        if (greyClient == null || greyClient.isBlank()
                || !greyClient.equals(EsContextHolder.getContext().getClientId())) return false;
        if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)
                || !jwt.isAuthenticated() || !fixedTenantId.equals(jwt.getToken().getClaims().get("tenant_id"))
                || !greyClient.equals(jwt.getToken().getClaims().get("client_id"))) return false;
        // Both pickers use the same owner-scoped read without team negotiation. It does not
        // admit a task to team previews, signing, or any other team operation.
        if (http.getHeader("Team-Protocol") == null && (candidatePage(http, path)
                || ordinaryTasks && ordinaryRoute(http, path))) {
            return jwt.getToken().getClaims().get("jiacn") instanceof String owner
                    && !owner.isBlank() && !"0".equals(owner) && owner.equals(EsContextHolder.getContext().getJiacn());
        }
        if (!"GET".equals(http.getMethod())) return false;
        return "/agent/hall/overview".equals(path)
                || path.matches("/agent/conversations/[1-9][0-9]{0,18}/file-links");
    }

    private boolean candidatePage(HttpServletRequest http, String path) {
        if (!"GET".equals(http.getMethod())) return false;
        var task = TEAM_TASK.matcher(path);
        if (!task.matches() || !"assignee-candidates".equals(task.group(2))) return false;
        String id = task.group(1);
        if (!teamCanaries.contains(id) && !(ordinaryTasks && ORDINARY_ID.matcher(id).matches())) return false;
        // Check names and cardinality on the same decoded parameters Spring binds. Values,
        // including bounds and the opaque cursor, belong to the existing candidate service.
        var params = http.getParameterMap();
        if (params.isEmpty()) return http.getQueryString() == null;
        return params.entrySet().stream().allMatch(p -> ("pageSize".equals(p.getKey()) || "afterAgentId".equals(p.getKey()))
                && p.getValue().length == 1 && !p.getValue()[0].isBlank());
    }

    private boolean ordinaryRoute(HttpServletRequest http, String path) {
        boolean get = "GET".equals(http.getMethod()), post = "POST".equals(http.getMethod());
        if (get && ORDINARY_FILES.matcher(path).matches()) {
            String query = http.getQueryString();
            return query == null || query.matches("cursor=[A-Za-z0-9_-]+");
        }
        if (ordinaryQuotes && ORDINARY_EDIT.matcher(path).matches()) {
            if (http.getQueryString() == null) return get || "PUT".equals(http.getMethod());
            return get && http.getHeader("Idempotency-Key") == null
                    && "includeScopeOptions=true".equals(http.getQueryString());
        }
        // The draft controller accepts only the optional opaque cursor for list reads.
        if (get && "/agent/hall/drafts".equals(path)) return true;
        if (http.getQueryString() != null) return false;
        if (post && ORDINARY_RECOMMEND.matcher(path).matches()) return true;
        if (post && ordinaryQuotes && ORDINARY_QUOTES.matcher(path).matches()) return true;
        if (post && Set.of("/agent/tasks/creation-operations/v2", "/agent/tasks/search",
                "/agent/tasks/status-counts", "/agent/hall/drafts").contains(path)) return true;
        if (get && ("/agent/tasks/creation-operations/v2/request".equals(path)
                || "/agent/hall/submissions/request".equals(path)
                || ORDINARY_DETAIL.matcher(path).matches())) return true;
        var draft = DRAFT.matcher(path);
        return draft.matches() && (draft.group(1) == null ? get || "PUT".equals(http.getMethod()) : post);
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
        if (http.getHeader("Team-Protocol")!=null) {
            if (teamCanaries.isEmpty() || !java.util.Collections.list(http.getHeaders("Team-Protocol")).equals(java.util.List.of("team-node-1"))
                    || !("127.0.0.1".equals(http.getRemoteAddr()) || "::1".equals(http.getRemoteAddr())
                    || "0:0:0:0:0:0:0:1".equals(http.getRemoteAddr()))) return false;
            if ("POST".equals(http.getMethod()) && TEAM_NATIVE_POST.matcher(path).matches()) return true;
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
