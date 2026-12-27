package cn.jia.chat.api;

import cn.jia.agent.team.*;
import cn.jia.chat.service.ChatDeliveryReviewContract;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamChatWireTest {
    private static final String HASH="a".repeat(64);
    @Test void missingNegotiationAndAmbiguousKeyAreRejectedBeforeAnyDecision() {
        var request=new org.springframework.mock.web.MockHttpServletRequest("POST","/delivery-review-operations");
        assertEquals("TEAM_CAPABILITY_REQUIRED",assertThrows(TeamPortException.class,
                ()->TeamChatWire.actor(null,null,request)).code());
        request.addHeader("Idempotency-Key","a".repeat(16));
        request.addHeader("Idempotency-Key","b".repeat(16));
        assertThrows(TeamPortException.class,()->TeamChatWire.key(request));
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
