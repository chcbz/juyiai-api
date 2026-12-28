package cn.jia.chat.api;

import cn.jia.agent.team.*;
import cn.jia.chat.service.ChatDeliveryReviewContract.Receipt;
import cn.jia.core.config.ApiJsonInput;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.core.security.TenantClaimPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamFields.*;

final class TeamChatWire {
    private TeamChatWire() { }
    // The signed subject is the payer; only jiacn identifies the personal owner.
    record Actor(String actorId,String tenantId,String clientId,String ownerJiacn) {
        Actor {
            exact(actorId,100);
            TenantClaimPolicy.exact(tenantId);
            exact(clientId,50);
            exact(ownerJiacn,50);
            if ("0".equals(ownerJiacn)) throw missing();
        }
    }
    static Actor actor(Authentication auth,FixedTenantAdmissionPolicy admission,HttpServletRequest request) {
        if (!"team-2".equals(request.getHeader("Team-Protocol"))) throw new TeamFailure("TEAM_CAPABILITY_REQUIRED");
        require(Collections.list(request.getHeaders("Team-Protocol")).size()==1);
        if ("GET".equals(request.getMethod())) require(request.getContentLengthLong()<=0 && request.getHeader("Transfer-Encoding")==null);
        if (!(auth instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) throw missing();
        var claims=jwt.getToken().getClaims();
        if (!(claims.get("sub") instanceof String payer) || !(claims.get("client_id") instanceof String client)
                || !(claims.get("jiacn") instanceof String owner)) throw missing();
        try {
            var actor=new Actor(payer,TenantClaimPolicy.resolve(claims),client,owner);
            admission.requireAdmitted(actor.tenantId(),actor.clientId());
            return actor;
        } catch (IllegalArgumentException unauthorized) { throw missing(); }
    }
    private static void exact(String text,int maxBytes) {
        // codePoints combines valid pairs; any remaining surrogate is unpaired.
        if (text==null || text.isEmpty() || text.getBytes(StandardCharsets.UTF_8).length>maxBytes
                || padding(text.codePointAt(0)) || padding(text.codePointBefore(text.length()))
                || text.codePoints().anyMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.SURROGATE)) throw missing();
    }
    private static boolean padding(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
    static String key(HttpServletRequest request) {
        var keys=Collections.list(request.getHeaders("Idempotency-Key"));
        require(keys.size()==1 && keys.getFirst().matches("[!-~]{16,100}"));
        return keys.getFirst();
    }
    record Command(String task,TeamAccess.Revision action) { }
    static Command revision(HttpServletRequest request) {
        try {
            var bytes=ApiJsonInput.readData(request,131072,false);
            return revision(TeamJson.object(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()));
        } catch (java.io.IOException | org.springframework.http.converter.HttpMessageNotReadableException bad) { throw invalid(); }
    }
    static Command revision(Map<String,Object> m) {
        require(m.keySet().equals(Set.of("taskId","action","planId","generation","controlVersion","deliveryRef","targetNodeIds","instruction"))
                && "TEAM_REVISION_V1".equals(m.get("action")));
        var d=map(m.get("deliveryRef"));
        require(d.keySet().equals(Set.of("deliveryId","deliveryVersion","batchSha256")));
        if (!(m.get("targetNodeIds") instanceof List<?> nodes) || nodes.isEmpty() || nodes.size()>24
                || !nodes.stream().allMatch(String.class::isInstance) || !(m.get("instruction") instanceof String instruction)) throw invalid();
        var delivery=new TeamAccess.Delivery(text(d,"deliveryId"),text(d,"deliveryVersion"),text(d,"batchSha256"));
        return new Command(text(m,"taskId"),new TeamAccess.Revision(text(m,"planId"),decimal(m,"generation"),decimal(m,"controlVersion"),
                delivery,nodes.stream().map(String.class::cast).toList(),instruction));
    }
    static TeamReview.Accept accept(JsonNode n) {
        try {
            if (!n.isObject() || n.size()!=14 || !n.path("schemaVersion").isInt() || n.path("schemaVersion").intValue()!=2
                    || !"ACCEPT".equals(n.path("decision").textValue()) || !n.path("conversationId").isNull()
                    || !n.path("conversationGeneration").isNull() || !n.path("instruction").isNull()
                    || !n.path("sourceSelectors").isArray() || !n.path("sourceSelectors").isEmpty()) throw invalid();
            var fields=new HashMap<String,Object>();
            for (String field:List.of("deliveryId","expectedTaskVersion","expectedDeliveryVersion","expectedAssignmentRevision",
                    "batchSha256","planId","allocationRevision","allocationDigest")) {
                if (!n.path(field).isString()) throw invalid();
                fields.put(field,n.path(field).textValue());
            }
            require(text(fields,"batchSha256").matches("[a-f0-9]{64}") && text(fields,"allocationDigest").matches("[a-f0-9]{64}"));
            return new TeamReview.Accept(text(fields,"deliveryId"),decimal(fields,"expectedTaskVersion"),decimal(fields,"expectedDeliveryVersion"),
                    decimal(fields,"expectedAssignmentRevision"),text(fields,"batchSha256"),text(fields,"planId"),decimal(fields,"allocationRevision"),
                    text(fields,"allocationDigest"));
        } catch (IllegalArgumentException malformed) { throw invalid(); }
    }
    static Receipt receipt(TeamReview.Receipt r,String task,String delivery,String operation) {
        if (r==null || !task.equals(r.taskId()) || !TeamPlan.id(r.deliveryId()) || !TeamPlan.id(r.operationId())
                || delivery!=null && !delivery.equals(r.deliveryId()) || operation!=null && !operation.equals(r.operationId())
                || !"COMPLETED".equalsIgnoreCase(r.taskState()) || !"ACCEPTED".equalsIgnoreCase(r.deliveryState())
                || r.taskVersion()<0 || r.deliveryVersion()<0) throw unavailable();
        return new Receipt(1,r.operationId(),task,r.deliveryId(),"ACCEPT","COMMITTED","1","COMPLETED",Long.toString(r.taskVersion()),
                "ACCEPTED",Long.toString(r.deliveryVersion()),null,null,null,null,false);
    }
}
