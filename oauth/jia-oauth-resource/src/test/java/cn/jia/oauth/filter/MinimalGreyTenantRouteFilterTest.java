package cn.jia.oauth.filter;

import cn.jia.core.context.EsContextHolder;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class MinimalGreyTenantRouteFilterTest {
    @AfterEach void clear() { EsContextHolder.clearContext(); SecurityContextHolder.clearContext(); }
    @Test void ordinaryCreationIsScopedAndIndependentOfSeededTeamTasks() throws Exception {
        var ctx = EsContextHolder.getContext(); ctx.setTenantId("71901"); ctx.setClientId("local"); ctx.setJiacn("owner");
        String path = "/agent/tasks/creation-operations/v2";
        var open = new MinimalGreyTenantRouteFilter(true, "71901", "local",
                java.util.Set.of(), java.util.Set.of(), false, true);
        var closed = new MinimalGreyTenantRouteFilter(true, "71901", "local");
        assertFalse(through(open, "POST", path, null));
        for (String tenant : java.util.List.of("0", "71902", "71901")) {
            var jwt = Jwt.withTokenValue("test").header("alg", "none").subject("user")
                    .claim("tenant_id", tenant).claim("client_id", "local").claim("jiacn", "owner").build();
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, java.util.List.of()));
            assertEquals("71901".equals(tenant), through(open, "POST", path, null));
            assertEquals("71901".equals(tenant), through(open, "GET", path + "/request", null));
        }
        String drafts = "/agent/hall/drafts", draft = drafts + "/hdr_" + "a".repeat(32);
        for (String route : java.util.List.of(drafts, draft + "/submit", draft + "/discard",
                "/agent/tasks/search", "/agent/tasks/status-counts")) {
            assertFalse(through(closed, "POST", route, null));
            assertTrue(through(open, "POST", route, null));
            assertFalse(through(open, "POST", route, "team-2"));
        }
        assertTrue(through(open, "PUT", draft, null));
        assertTrue(through(open, "GET", draft, null));
        assertFalse(through(open, "POST", draft, null));
        assertFalse(through(open, "GET", draft + "/submit", null));
        assertFalse(through(open, "POST", drafts + "/anything/submit", null));
        assertTrue(through(open, "GET", "/agent/tasks/72", null));
        String files = "/agent/tasks/72/file-links";
        assertTrue(through(open, "GET", files, null));
        assertFalse(through(closed, "GET", files, null));
        assertFalse(through(open, "GET", files, "team-2"));
        assertFalse(through(open, "POST", files, null));
        assertFalse(through(open, "DELETE", files + "/id", null));
        assertFalse(through(open, "GET", "/agent/tasks/072/file-links", null));
        for (String query : java.util.List.of("cursor=Ab-0_", "cursor=", "cursor=a&cursor=b", "owner=other")) {
            var read = new MockHttpServletRequest("GET", files);
            read.setQueryString(query);
            var called = new AtomicBoolean();
            open.doFilter(read, new MockHttpServletResponse(), (r,s) -> called.set(true));
            assertEquals("cursor=Ab-0_".equals(query), called.get());
        }
        assertFalse(through(open, "GET", "/agent/tasks/search", null));
        assertFalse(through(open, "POST", "/agent/tasks/72/cancel", null));
        ctx.setJiacn("another"); assertFalse(through(open, "GET", draft, null)); ctx.setJiacn("owner");
        assertFalse(through(closed, "POST", path, null));
        assertFalse(through(closed, "GET", path + "/request", null));
        assertFalse(through(open, "POST", path, "team-2"));
        assertFalse(through(open, "GET", path, null));
        assertFalse(through(open, "POST", path + "/request", null));
        assertFalse(through(open, "POST", "/agent/tasks/creation-operations", null));
        assertFalse(through(open, "POST", "/agent/tasks/72/team/confirmations", "team-2"));
        var req = new MockHttpServletRequest("GET", path + "/request"); req.setQueryString("tenant_id=0");
        var res = new MockHttpServletResponse(); open.doFilter(req, res, (r,s) -> fail()); assertEquals(403, res.getStatus());
        ctx.setClientId("other"); assertFalse(through(open, "POST", path, null));
        ctx.setClientId("local"); ctx.setTenantId("0"); assertFalse(through(open, "GET", path + "/request", null));
    }
    @Test void freshTaskDiscoveryDoesNotOptIntoTeamOrProviderActions() throws Exception {
        var ctx = EsContextHolder.getContext();
        ctx.setTenantId("71901"); ctx.setClientId("local"); ctx.setJiacn("buyer");
        var jwt = Jwt.withTokenValue("test").header("alg", "none").subject("user")
                .claim("tenant_id", "71901").claim("client_id", "local").claim("jiacn", "buyer").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, java.util.List.of()));
        var filter = new MinimalGreyTenantRouteFilter(true, "71901", "local",
                java.util.Set.of("81"), java.util.Set.of(), false, true);
        var canaryOnly = new MinimalGreyTenantRouteFilter(true, "71901", "local", java.util.Set.of("81"));
        String fresh = "/agent/tasks/82", canary = "/agent/tasks/81", candidates = "/assignee-candidates";
        assertTrue(through(filter, "GET", fresh + candidates, null));
        assertTrue(through(filter, "POST", fresh + "/recommend", null));
        assertFalse(through(canaryOnly, "GET", fresh + candidates, null));
        assertFalse(through(canaryOnly, "POST", canary + "/recommend", null));
        assertTrue(through(canaryOnly, "GET", canary + candidates, null));
        assertTrue(through(filter, "GET", canary + "/team/options", "team-2"));
        assertFalse(through(filter, "GET", fresh + "/team/options", "team-2"));
        assertFalse(through(filter, "POST", fresh + "/team/previews", "team-2"));
        assertFalse(through(filter, "POST", fresh + "/team/confirmations", "team-2"));
        assertFalse(through(filter, "POST", fresh + candidates, null));
        assertFalse(through(filter, "GET", fresh + "/recommend", null));
        assertFalse(through(filter, "GET", "/agent/tasks/082" + candidates, null));
        assertFalse(through(filter, "POST", "/agent/tasks/082/recommend", null));
        for (String detail : java.util.List.of(fresh, canary)) {
            assertFalse(through(filter, "GET", detail + candidates, "team-2"));
            assertFalse(through(filter, "POST", detail + "/recommend", "team-2"));
            var page = new MockHttpServletRequest("GET", detail + candidates);
            page.addParameter("pageSize", "50");
            var called = new AtomicBoolean();
            filter.doFilter(page, new MockHttpServletResponse(), (r,s) -> called.set(true));
            assertTrue(called.get());
            page.addParameter("afterAgentId", "agt_" + "a".repeat(32));
            called.set(false);
            filter.doFilter(page, new MockHttpServletResponse(), (r,s) -> called.set(true));
            assertTrue(called.get());
            page.addParameter("pageSize", "1");
            filter.doFilter(page, new MockHttpServletResponse(), (r,s) -> fail());
            page.removeParameter("pageSize"); page.addParameter("tenant_id", "0");
            filter.doFilter(page, new MockHttpServletResponse(), (r,s) -> fail());
        }
        var post = new MockHttpServletRequest("POST", fresh + "/recommend");
        post.setQueryString("client_id=other");
        filter.doFilter(post, new MockHttpServletResponse(), (r,s) -> fail());
        ctx.setJiacn("provider");
        assertFalse(through(filter, "GET", canary + candidates, null));
        assertFalse(through(filter, "POST", fresh + "/recommend", null));
        ctx.setJiacn("buyer"); ctx.setClientId("other");
        assertFalse(through(filter, "GET", fresh + candidates, null));
        ctx.setClientId("local"); ctx.setTenantId("0");
        assertFalse(through(filter, "POST", fresh + "/recommend", null));
    }

    @Test void quoteIssuanceRequiresBothSwitchesAndNeverOpensAssignmentOrPayment() throws Exception {
        var ctx=EsContextHolder.getContext();ctx.setTenantId("71901");ctx.setClientId("local");ctx.setJiacn("buyer");
        var jwt=Jwt.withTokenValue("test").header("alg","none").subject("user")
                .claim("tenant_id","71901").claim("client_id","local").claim("jiacn","buyer").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,java.util.List.of()));
        String path="/agent/tasks/82/quotes";
        for(boolean ordinary:new boolean[]{false,true})for(boolean quotes:new boolean[]{false,true}) {
            var filter=new MinimalGreyTenantRouteFilter(true,"71901","local",java.util.Set.of(),java.util.Set.of(),false,ordinary,quotes);
            assertEquals(ordinary && quotes,through(filter,"POST",path,null));
            assertFalse(through(filter,"GET",path,null));
            assertFalse(through(filter,"POST",path,"team-2"));
            for(String route:java.util.List.of("/agent/tasks/082/quotes","/agent/tasks/82/assign","/agent/tasks/82/point-and-deliberate",
                    "/agent/tasks/82/quotes/confirm","/economy/pay"))
                assertFalse(through(filter,"POST",route,null));
            for(String route:java.util.List.of("/economy/capabilities","/agent/skill-products","/agent/agt_sm/skills",
                    "/agent/tasks/82/requirements/current","/agent/tasks/82/assignment-operation",
                    "/agent/tasks/82/point-and-deliberate/request","/internal/agent/skill-installations/si_demo/package"))assertFalse(through(filter,"GET",route,null));
            for(String route:java.util.List.of("/agent/skill-orders/quotes","/agent/agt_sm/skill-changes",
                    "/internal/agent/skill-management/results"))assertFalse(through(filter,"POST",route,null));
            var post=new MockHttpServletRequest("POST",path);post.setQueryString("owner=other");
            filter.doFilter(post,new MockHttpServletResponse(),(r,s)->fail());
            ctx.setJiacn("other");assertFalse(through(filter,"POST",path,null));ctx.setJiacn("buyer");
        }
    }

    @Test void scopeEditSharesQuoteAdmissionButDoesNotExpandTeamOrLinkRoutes() throws Exception {
        var ctx=EsContextHolder.getContext();ctx.setTenantId("71901");ctx.setClientId("local");ctx.setJiacn("buyer");
        var jwt=Jwt.withTokenValue("test").header("alg","none").subject("user")
                .claim("tenant_id","71901").claim("client_id","local").claim("jiacn","buyer").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,java.util.List.of()));
        String path="/agent/tasks/82/requirements/edit", options="includeScopeOptions=true";
        for(boolean ordinary:new boolean[]{false,true})for(boolean quotes:new boolean[]{false,true}) {
            var filter=new MinimalGreyTenantRouteFilter(true,"71901","local",java.util.Set.of("82"),java.util.Set.of(),false,ordinary,quotes);
            for(String method:java.util.List.of("GET","PUT")) {
                assertEquals(ordinary && quotes,through(filter,method,path,null));
                assertFalse(through(filter,method,path,"team-2"));
                assertFalse(through(filter,method,path.replace("82","082"),null));
                assertFalse(through(filter,method,path.replace("82","0"),null));
                for(String query:java.util.List.of(options,options+"&"+options,options+"&owner=other","includeScopeOptions=false")) {
                    var req=new MockHttpServletRequest(method,path);req.setQueryString(query);
                    var called=new AtomicBoolean();
                    filter.doFilter(req,new MockHttpServletResponse(),(r,s)->called.set(true));
                    assertEquals(ordinary && quotes && "GET".equals(method) && options.equals(query),called.get());
                    req.addHeader("Idempotency-Key","receipt");
                    filter.doFilter(req,new MockHttpServletResponse(),(r,s)->fail());
                }
                ctx.setJiacn("other");assertFalse(through(filter,method,path,null));ctx.setJiacn("buyer");
            }
            assertFalse(through(filter,"POST",path,null));
            assertFalse(through(filter,"PUT","/agent/tasks/82/file-links",null));
        }
    }

    @Test void teamCanaryIsOptInAndRequiresExactScopeProtocolAndLane() throws Exception {
        var context=EsContextHolder.getContext(); context.setTenantId("1");context.setClientId("grey-client");
        var jwt=Jwt.withTokenValue("test").header("alg","none").subject("user")
                .claim("tenant_id","1").claim("client_id","grey-client").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,java.util.List.of()));
        String path="/agent/tasks/demo/team/options";
        var open=new MinimalGreyTenantRouteFilter(true,"1","grey-client",java.util.Set.of("demo"));
        var closed=new MinimalGreyTenantRouteFilter(true,"1","grey-client");
        var detail="/agent/tasks/demo";
        assertTrue(through(open,"GET",detail,null));
        assertFalse(through(closed,"GET",detail,null));
        assertFalse(through(open,"POST",detail,"team-2"));
        assertFalse(through(open,"GET","/agent/tasks/other",null));
        var reserved=new MinimalGreyTenantRouteFilter(true,"1","grey-client",java.util.Set.of("search","status-counts","creation-operations"));
        for (String name:java.util.List.of("search","status-counts","creation-operations"))
            assertFalse(through(reserved,"GET","/agent/tasks/"+name,null));
        var query=new MockHttpServletRequest("GET",detail); query.setQueryString("override=true");
        var denied=new MockHttpServletResponse();
        open.doFilter(query,denied,(r,s)->fail("query must not pass"));
        assertEquals(403,denied.getStatus());
        assertFalse(through(closed,"GET",path,"team-2"));
        assertTrue(through(open,"GET",path,"team-2"));
        String resultPath=detail+"/team/deliveries/td_1/results";
        assertTrue(through(open,"GET",resultPath,"team-2"));
        assertFalse(through(open,"GET",resultPath,null));
        assertFalse(through(open,"POST",resultPath,"team-2"));
        assertFalse(through(open,"GET",resultPath+"/draft","team-2"));
        assertTrue(through(open,"POST","/agent/tasks/demo/team/confirmations","team-2"));
        assertFalse(through(open,"GET",path,"team-node-1"));
        assertFalse(through(open,"GET",path.replace("demo","stranger"),"team-2"));
        assertFalse(through(open,"POST","/agent/tasks/demo/team/confirmations/extra","team-2"));
        assertFalse(through(open,"GET","/agent/tasks/demo/workspace","team-2"));
        context.setClientId("other"); assertFalse(through(open,"GET",path,"team-2"));context.setClientId("grey-client");
        String run="/internal/agent/executions/e/runs/r/";
        assertFalse(through(open,"POST",run+"team/context","team-node-1"));
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("rt",null,"AGENT_RUNTIME_NARROW"));
        assertFalse(through(open,"GET",path,"team-2"));
        assertFalse(through(open,"GET",detail,null));
        for(String action:java.util.List.of("team/context","team/admission","team/consume","team/receipt","inputs/x/content","outputs/x/content")) {
            assertFalse(through(closed,"POST",run+action,"team-node-1"));
            assertFalse(through(open,"POST",run+action,"team-2"));
            assertTrue(through(open,"POST",run+action,"team-node-1"));
        }
    }
    @Test void providerPolicyRequiresSeparateExactAgentOptInAndHumanLane() throws Exception {
        var context=EsContextHolder.getContext(); context.setTenantId("1"); context.setClientId("grey-client");
        var jwt=Jwt.withTokenValue("test").header("alg","none").subject("user")
                .claim("tenant_id","1").claim("client_id","grey-client").claim("jiacn","owner").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,java.util.List.of()));
        String agent="agt_"+"a".repeat(32), path="/agent/"+agent+"/external-service-policy";
        var tasks=java.util.Set.of("demo"); var providers=java.util.Set.of(agent);
        var open=new MinimalGreyTenantRouteFilter(true,"1","grey-client",tasks,providers);
        assertFalse(through(new MinimalGreyTenantRouteFilter(true,"1","grey-client",tasks),"PUT",path,null));
        assertFalse(through(new MinimalGreyTenantRouteFilter(true,"1","grey-client",java.util.Set.of(),providers),"GET",path,null));
        assertThrows(IllegalArgumentException.class,()->new MinimalGreyTenantRouteFilter(true,"1","grey-client",tasks,java.util.Set.of("*")));
        assertTrue(through(open,"GET",path,null)); assertTrue(through(open,"PUT",path,null));
        assertTrue(through(open,"GET",path+"/request",null));
        assertFalse(through(open,"PUT",path+"/request",null)); assertFalse(through(open,"POST",path,null));
        assertFalse(through(open,"GET",path,"team-node-1"));
        assertFalse(through(open,"GET",path.replace(agent,"agt_"+"b".repeat(32)),null));
        var req=new MockHttpServletRequest("GET",path); req.setQueryString("agentId="+agent);
        var denied=new MockHttpServletResponse(); open.doFilter(req,denied,(r,s)->fail()); assertEquals(403,denied.getStatus());
        context.setClientId("other"); assertFalse(through(open,"GET",path,null)); context.setClientId("grey-client");
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("rt",null,"AGENT_RUNTIME_NARROW"));
        assertFalse(through(open,"GET",path,null));
    }
    @Test void offerConfirmationHasIndependentSwitchAndExactApprovedCoordinates() throws Exception {
        var context=EsContextHolder.getContext(); context.setTenantId("1"); context.setClientId("grey-client");
        var jwt=Jwt.withTokenValue("test").header("alg","none").subject("user")
                .claim("tenant_id","1").claim("client_id","grey-client").claim("jiacn","owner").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,java.util.List.of()));
        String id="agt_"+"a".repeat(32), path="/agent/"+id+"/team-supply/approved-a";
        var tasks=java.util.Set.of("demo"); var agents=java.util.Set.of(id);
        var off=new MinimalGreyTenantRouteFilter(true,"1","grey-client",tasks,agents);
        var open=new MinimalGreyTenantRouteFilter(true,"1","grey-client",tasks,agents,true);
        String list="/agent/"+id+"/team-supply";
        assertFalse(through(off,"GET",list,null));
        assertTrue(through(open,"GET",list,null));
        assertFalse(through(open,"PUT",list,null));
        assertFalse(through(off,"GET",path,null));
        assertFalse(through(off,"PUT",path,null));
        assertTrue(through(open,"GET",path,null));
        assertTrue(through(open,"PUT",path,null));
        assertTrue(through(open,"GET",path+"/request",null));
        assertFalse(through(open,"PUT",path+"/request",null));
        assertFalse(through(open,"POST",path,null));
        assertFalse(through(open,"GET",path,"team-2"));
        assertFalse(through(open,"GET",path.replace(id,"agt_"+"b".repeat(32)),null));
        assertFalse(through(open,"PUT",path+"%2Fother",null));
        var req=new MockHttpServletRequest("PUT",path);
        open.doFilter(req,new MockHttpServletResponse(),(r,response)->{
            assertEquals(id,r.getAttribute("cyf.team.grey.supplyAgent"));
            assertEquals("approved-a",r.getAttribute("cyf.team.grey.supplyApproval"));
            assertNull(r.getAttribute("cyf.team.grey.policyAgent"));
        });
        req.setQueryString("accepted=true");
        var denied=new MockHttpServletResponse(); open.doFilter(req,denied,(r,response)->fail()); assertEquals(403,denied.getStatus());
        context.setClientId("elsewhere"); assertFalse(through(open,"GET",path,null));
    }
    private boolean through(MinimalGreyTenantRouteFilter filter,String method,String path,String protocol) throws Exception {
        var req=new MockHttpServletRequest(method,path);if(protocol!=null)req.addHeader("Team-Protocol",protocol);
        var res=new MockHttpServletResponse();var passed=new AtomicBoolean();
        filter.doFilter(req,res,(r,s)->passed.set(true));
        if(!passed.get()) assertEquals(403,res.getStatus());return passed.get();
    }
    @Test void disabledNormalDeploymentDoesNotApplyRouteGate() throws Exception {
        EsContextHolder.getContext().setTenantId("0");
        var request = new MockHttpServletRequest("POST", "/agent/tasks");
        var response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        new MinimalGreyTenantRouteFilter(false, "", null).doFilter(request, response, (a,b) -> called.set(true));
        assertTrue(called.get());
    }
    @Test void fixedModeRejectsUnauthenticatedAndTenantZeroBusinessNamespaces() throws Exception {
        for (String[] route : new String[][]{{"GET","/wx/mp/checksignature"},{"GET","/wx/mp/oauth2/access_token"},
                {"GET","/agent/map"},{"GET","/economy/wallet"},{"GET","/login/register"},
                {"POST","/login/resetPassword"}}) assertDenied(route[0], route[1]);
        for (String[] route : new String[][]{{"GET","/login/index.html"},{"GET","/login/css/login.css"},
                {"POST","/login"},{"GET","/oauth2/authorize"},{"POST","/oauth2/token"},
                {"GET","/.well-known/openid-configuration"},{"GET","/oauth/confirm_access"},
                {"GET","/actuator/health"},{"POST","/agent/runtime/v1/enroll"},
                {"POST","/agent/runtime/v1/session"},{"POST","/agent/runtime/v1/heartbeat"}})
            assertPassed(route[0], route[1]);
        EsContextHolder.getContext().setTenantId("0");
        assertDenied("GET", "/agent/map");
        assertDenied("GET", "/user/my");
        assertDenied("POST", "/agent/runtime/v1/installations");
        assertDenied("GET", "/ws/agent/channel");
    }
    @Test void tenantOneAllowsMinimalSurfaceAndRejectsLegacySideEffects() throws Exception {
        EsContextHolder.getContext().setTenantId("1");
        for (String[] route : new String[][]{{"GET","/resource"},{"GET","/user/my"},{"GET","/agent/map"},{"POST","/agent/roster"},
                {"GET","/agent/personas/catalog"},{"POST","/agent/personas/wuyong/bind"},
                {"GET","/agent/agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"PUT","/agent/agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/status"},
                {"POST","/agent/runtime/v1/installations"},{"GET","/agent/runtime/v1/installations/rti_1"},
                {"POST","/agent/runtime/v1/installations/rti_1/revoke"},{"POST","/agent/runtime/v1/enroll"},
                {"POST","/agent/runtime/v1/session"},{"POST","/agent/runtime/v1/heartbeat"},
                {"POST","/agent/runtime/v1/commands/msg-1/acks"},{"GET","/ws/agent/channel"},
                {"POST","/chat/stream"},{"GET","/chat/conversation/events"},{"GET","/chat/conversation/messages"}})
            assertPassed(route[0], route[1]);
        for (String[] route : new String[][]{{"POST","/agent/tasks"},{"GET","/agent/tasks/task-1"},{"POST","/user/my"},
                {"GET","/user/get"},{"GET","/user/list"},{"GET","/user/my/"},{"GET","/user/my-extra"},
                {"GET","/economy/wallet"},{"POST","/chat/library/documents"},
                {"GET","/agent/stats"},{"GET","/agent/runtime/v1/enroll"},
                {"GET","/agent/runtime/v1/session"},{"POST","/agent/runtime/v1/commands/msg-1/retry"}})
            assertDenied(route[0], route[1]);
    }
    @Test void workspaceRoutesAreNarrowAndRequireTheFixedTenant() throws Exception {
        String base = "/agent/personal-workspace";
        for (String tenant : new String[]{null, "0"}) {
            EsContextHolder.getContext().setTenantId(tenant);
            assertDenied("GET", base + "/files");
            assertDenied("POST", base + "/files");
        }
        EsContextHolder.getContext().setTenantId("1");
        for (String[] route : new String[][]{{"GET", "/files"}, {"POST", "/files"},
                {"GET", "/files/f1"}, {"PATCH", "/files/f1"}, {"GET", "/files/f1/versions"},
                {"POST", "/files/f1/versions"}, {"POST", "/files/f1/trash"}, {"POST", "/files/f1/restore"},
                {"GET", "/files/f1/usage"}, {"GET", "/files/f1/versions/1/content"},
                {"GET", "/files/f1/versions/1/preview"}, {"GET", "/files/f1/versions/1/preview/parts/content"},
                {"GET", "/operations/op1"}}) assertPassed(route[0], base + route[1]);
        for (String[] route : new String[][]{{"DELETE", "/files/f1"}, {"PUT", "/files/f1"},
                {"POST", "/operations/op1"}, {"POST", "/executions"}, {"GET", "/executions/e1"},
                {"POST", "/files/f1/links"}, {"GET", "/files/f1/versions/0/content"},
                {"POST", "/files/f1/versions/1/content"}, {"GET", "/files/f1/unknown"}})
            assertDenied(route[0], base + route[1]);
    }

    @Test void executionRequiresNativeAuthenticationAndExactTenantMethodAndPath() throws Exception {
        String commands = "/internal/agent/executions/commands";
        String run = "/internal/agent/executions/e1/runs/r1/";
        EsContextHolder.getContext().setTenantId("1");
        EsContextHolder.getContext().setClientId("grey-client");
        assertDenied("GET", commands);
        var auth = new TestingAuthenticationToken("runtime", null, "AGENT_RUNTIME_NARROW");
        var jwt = Jwt.withTokenValue("test").header("alg", "none").subject("user").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, auth.getAuthorities()));
        assertDenied("GET", commands);
        SecurityContextHolder.getContext().setAuthentication(auth);
        EsContextHolder.getContext().setClientId("other-client");
        assertDenied("GET", commands);
        EsContextHolder.getContext().setClientId("grey-client");
        assertPassed("GET", commands);
        for (String op : new String[]{"lease", "lease/renew", "inputs", "activity", "resume", "usage",
                "failure", "result-commits/m1"}) assertPassed("POST", run + op);
        assertDenied("POST", commands);
        assertDenied("GET", run + "lease");
        for (String op : new String[]{"lease/", "lease%2frenew", "result-commits/..", "effects/id/start",
                "provider-usage", "business/a/commit"}) assertDenied("POST", run + op);
        for (boolean browser : new boolean[]{false, true}) {
            var req = new MockHttpServletRequest("GET", commands);
            if (browser) req.addHeader("Origin", "https://example.invalid"); else req.setQueryString("a=b");
            var res = new MockHttpServletResponse();
            new MinimalGreyTenantRouteFilter(true, "1", "grey-client").doFilter(req, res, (a,b) -> fail());
            assertEquals(403, res.getStatus());
        }
        EsContextHolder.getContext().setTenantId("0");
        assertDenied("GET", commands);
        assertDenied("POST", run + "lease");
    }

    @Test void greyReadOnlyRequiresMatchingUserAndDoesNotEnableGrantsOrCommissionWrites() throws Exception {
        EsContextHolder.getContext().setTenantId("1");
        EsContextHolder.getContext().setClientId("grey-client");
        String links = "/agent/conversations/123/file-links";
        assertDenied("GET", links);
        var jwt = Jwt.withTokenValue("test").header("alg", "none").subject("user")
                .claim("tenant_id", "1").claim("client_id", "grey-client").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, java.util.List.of()));
        for (String route : new String[]{links, "/agent/hall/overview"}) {
            assertPassed("GET", route);
            assertDenied("POST", route);
            assertDenied("DELETE", route);
            EsContextHolder.getContext().setClientId("other");
            assertDenied("GET", route);
            EsContextHolder.getContext().setClientId("grey-client");
            var response = new MockHttpServletResponse();
            new MinimalGreyTenantRouteFilter(true, "1", null).doFilter(
                    new MockHttpServletRequest("GET", route), response, (a,b) -> fail());
            assertEquals(403, response.getStatus());
        }
        assertDenied("GET", "/agent/conversations/0/file-links");
        assertDenied("GET", "/agent/hall/items");
        assertDenied("POST", "/economy/events");
        assertDenied("POST", "/agent/my-schedules/plans/conversations/123/proposals/confirm");
        EsContextHolder.getContext().setTenantId("0");
        assertDenied("GET", links);
    }

    private void assertPassed(String method, String path) throws Exception {
        var request = new MockHttpServletRequest(method, path); var response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        new MinimalGreyTenantRouteFilter(true, "1", "grey-client").doFilter(request, response, (a,b) -> called.set(true));
        assertTrue(called.get(), method + " " + path);
    }
    private void assertDenied(String method, String path) throws Exception {
        var request = new MockHttpServletRequest(method, path); var response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        new MinimalGreyTenantRouteFilter(true, "1", "grey-client").doFilter(request, response, (a,b) -> called.set(true));
        assertFalse(called.get()); assertEquals(403, response.getStatus(), method + " " + path);
    }
}
