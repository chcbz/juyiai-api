package cn.jia.chat.api;

import cn.jia.agent.team.*;
import cn.jia.chat.service.ChatDeliveryReviewContract;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamChatWireTest {
    private static final String HASH="a".repeat(64);
    @Test void missingNegotiationAndAmbiguousKeyAreRejectedBeforeAnyDecision() {
        var request=new MockHttpServletRequest("POST","/delivery-review-operations");
        assertEquals("TEAM_CAPABILITY_REQUIRED",assertThrows(TeamPortException.class,
                ()->TeamChatWire.actor(null,null,request)).code());
        request.addHeader("Idempotency-Key","a".repeat(16));
        request.addHeader("Idempotency-Key","b".repeat(16));
        assertThrows(TeamPortException.class,()->TeamChatWire.key(request));
    }
    private static final Map<String,Object> CLAIMS=Map.of("sub","payer","tenant_id","tenant","client_id","client","jiacn","owner");
    private static final FixedTenantAdmissionPolicy ADMISSION=new FixedTenantAdmissionPolicy("tenant",null);
    private static MockHttpServletRequest negotiated() {
        var request=new MockHttpServletRequest("POST","/delivery-review-operations");
        request.addHeader("Team-Protocol","team-2");
        return request;
    }
    private static JwtAuthenticationToken jwt(Map<String,Object> claims) {
        var builder=Jwt.withTokenValue("fixture").header("alg","none");
        claims.forEach(builder::claim);
        return new JwtAuthenticationToken(builder.build(),List.of(),"untrusted-name");
    }
    private static JwtAuthenticationToken changed(String key,Object value) {
        var claims=new HashMap<>(CLAIMS);
        claims.put(key,value);
        return jwt(claims);
    }
    private static void hidden(Authentication auth,FixedTenantAdmissionPolicy admission) {
        var failure=assertThrows(TeamPortException.class,()->TeamChatWire.actor(auth,admission,negotiated()));
        assertEquals(404,failure.status());
        assertEquals("TEAM_NOT_FOUND",failure.code());
    }
    @Test void authenticatedClaimsKeepPayerAndOwnerDistinctRegardlessOfPrincipalName() {
        var actor=TeamChatWire.actor(jwt(CLAIMS),new FixedTenantAdmissionPolicy("tenant","client"),negotiated());
        assertEquals("payer",actor.actorId());
        assertEquals("owner",actor.ownerJiacn());
        assertEquals("tenant",actor.tenantId());
        assertEquals("client",actor.clientId());
        assertEquals("0",TeamChatWire.actor(changed("sub","0"),ADMISSION,negotiated()).actorId());
        hidden(changed("jiacn","0"),ADMISSION);
    }
    @Test void onlyAuthenticatedJwtWithAllRawStringClaimsIsAdmitted() {
        hidden(null,ADMISSION);
        hidden(UsernamePasswordAuthenticationToken.authenticated("payer","unused",List.of()),ADMISSION);
        var unauthenticated=jwt(CLAIMS);
        unauthenticated.setAuthenticated(false);
        hidden(unauthenticated,ADMISSION);
        for (String key:CLAIMS.keySet()) {
            var claims=new HashMap<>(CLAIMS);
            claims.remove(key);
            if (key.equals("tenant_id")) claims.put("tenantId","tenant");
            hidden(jwt(claims),ADMISSION);
            hidden(changed(key,42),ADMISSION);
        }
    }
    @Test void conflictingTenantClaimsAndUnadmittedScopesAreHidden() {
        hidden(changed("tenantId","other"),ADMISSION);
        hidden(changed("tenant_claim_version","2"),ADMISSION);
        hidden(changed("tenant_id","other"),ADMISSION);
        hidden(changed("client_id","other"),new FixedTenantAdmissionPolicy("tenant","client"));
    }
    @Test void exactUtf8LimitsAllowPairsAndInteriorSpacesButNeverMalformedOrPaddedIds() {
        String payer="😀".repeat(25),client="界".repeat(16)+"ab",owner="a "+"😀".repeat(12);
        String tenant="租".repeat(50); // Tenant length follows the shared claim policy, not the ID byte limit.
        var actor=TeamChatWire.actor(jwt(Map.of("sub",payer,"client_id",client,"jiacn",owner,"tenant_id",tenant,
                "tenantId",tenant,"tenant_claim_version","1")),new FixedTenantAdmissionPolicy(tenant,client),negotiated());
        assertEquals(payer,actor.actorId());
        assertEquals(client,actor.clientId());
        assertEquals(owner,actor.ownerJiacn());
        assertEquals(tenant,actor.tenantId());
        hidden(changed("sub",payer+"x"),ADMISSION);
        hidden(changed("client_id",client+"x"),ADMISSION);
        hidden(changed("jiacn",owner+"x"),ADMISSION);
        for (String key:List.of("sub","client_id","jiacn")) {
            for (String value:List.of(""," x","x ","\u00a0x","x\u2007","x\ny","x\u0085y","x\uD800","\uD800x","x\uDC00")) {
                hidden(changed(key,value),ADMISSION);
            }
        }
    }
    @Test void closedRevisionWireHasNoImplicitTargetsOrSender() {
        var wire=new HashMap<String,Object>(Map.of("taskId","t","action","TEAM_REVISION_V1","planId","p",
                "generation","1","controlVersion","3","deliveryRef",Map.of("deliveryId","d","deliveryVersion","1","batchSha256",HASH),
                "targetNodeIds",List.of("social","shots"),"instruction","修改"));
        assertEquals(List.of("shots","social"),TeamChatWire.revision(wire).action().targetNodeIds());
        for (var entry:Map.<String,Object>of("ownerJiacn","someone","action","CHAT","targetNodeIds",List.of(),
                "generation",1,"controlVersion","03","deliveryRef",Map.of()).entrySet()) {
            var invalid=new HashMap<>(wire); invalid.put(entry.getKey(),entry.getValue());
            assertThrows(TeamPortException.class,()->TeamChatWire.revision(invalid));
        }
    }
    @Test void acceptanceRequiresTeamSchemaAndCompleteAllocationAndConvertsOnlyCommittedReceipts() {
        var mapper=JsonMapper.builder().build();
        var body=new LinkedHashMap<>(ChatDeliveryReviewContract.body(new ChatDeliveryReviewContract.Accept("d",10,1,2,HASH)));
        assertThrows(TeamPortException.class,()->TeamChatWire.accept(mapper.valueToTree(body)));
        body.put("schemaVersion",2); body.put("planId","p"); body.put("allocationRevision","1"); body.put("allocationDigest",HASH);
        assertEquals(new TeamReview.Accept("d",10,1,2,HASH,"p",1,HASH),TeamChatWire.accept(mapper.valueToTree(body)));
        for (var entry:Map.<String,Object>of("payer","x","decision","REQUEST_CHANGES","instruction","text",
                "allocationDigest","wrong","allocationRevision",1,"schemaVersion",1,"sourceSelectors",List.of("a")).entrySet()) {
            var invalid=new HashMap<>(body); invalid.put(entry.getKey(),entry.getValue());
            assertThrows(TeamPortException.class,()->TeamChatWire.accept(mapper.valueToTree(invalid)));
        }
        var receipt=new TeamReview.Receipt("op","t","d","COMPLETED",11,"ACCEPTED",2);
        var data=TeamChatWire.receipt(receipt,"t","d",null);
        assertEquals("1",data.stateVersion()); assertEquals("COMMITTED",data.state()); assertEquals("11",data.taskVersion());
        assertThrows(TeamPortException.class,()->TeamChatWire.receipt(receipt,"t",null,"other"));
        assertThrows(TeamPortException.class,()->TeamChatWire.receipt(receipt,"other",null,"op"));
    }
}
