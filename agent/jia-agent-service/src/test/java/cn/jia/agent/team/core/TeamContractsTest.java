package cn.jia.agent.team.core;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.junit.jupiter.api.Test;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamCandidates.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamContractsTest {
    private static final String HASH="a".repeat(64);
    private static Target target(String slot,String owner,String id,long binding) {
        return new Target(slot,new Executor("0","web",owner,id,binding),"requester".equals(owner)?0:3,"c1",HASH,"Agent "+id,true);
    }
    private static TeamPlan campaign() {
        return TeamTemplates.resolve("campaign:1",List.of("shots","social")).compile(Map.of("copy","a","story","b"),
                List.of(new TeamPlan.Source("brief","file","1",HASH,12)),2);
    }
    @Test void directFrozenRoundTripHasNoNullableAuthorityOrWireLeak() {
        var team=List.of(target("copy","p1","a",11),target("story","p2","b",12));
        var lines=List.of(new TeamBilling.Line(team.getFirst().member(),"o1",101,5,96),
                new TeamBilling.Line(team.getLast().member(),"o2",59,2,57));
        var quote=new TeamBilling.Quote("q",HASH,"f1",500,Long.MAX_VALUE,lines,160,7,HASH);
        var plan=campaign();
        var f=new Frozen("p",HASH,plan,"MANUAL","r1","private-payer",7,3,HASH,HASH,TeamPlans.bindingDigest(plan,team),HASH,
                Map.of("enabled",false,"lockedSlots",List.of("copy"),"alternates",List.of(),"maxChanges",0,"expiresAtMs","0"),team,List.of(),quote,"");
        String json=TeamJson.canonical(f);
        assertEquals(f,TeamJson.read(json,Frozen.class));
        assertEquals("",TeamJson.read(json,Frozen.class).mandateId());
        assertEquals(json,TeamJson.canonical(TeamJson.read(json,Frozen.class)));
        String wire=TeamJson.canonical(TeamPlans.display(new TeamScope("0","web","requester","t"),f));
        for (String secret:List.of("private-payer","p1","p2","bindingId","executor","routeDigest","ownerJiacn","allocationDigest"))
            assertFalse(wire.contains(secret),secret);
        assertTrue(wire.contains("\"grossWen\":\"101\""));
        assertTrue(wire.contains("\"totalFeeWen\":\"7\""));
        assertThrows(TeamFailure.class,()->TeamPlans.verifyQuote(quote,HASH,team.stream().map(Target::member).toList(),"f1",Long.MAX_VALUE,Long.MAX_VALUE));
        assertThrows(TeamFailure.class,()->TeamPlans.verifyQuote(quote,HASH,team.reversed().stream().map(Target::member).toList(),"f1",Long.MAX_VALUE,1));
    }
    @Test void allFiveOwnershipOrdersAreLegalButSameRuntimeNeverIs() {
        for (var pair:List.of(List.of("requester","requester"),List.of("requester","B"),List.of("B","requester"),List.of("B","B"),List.of("B","C"))) {
            var lead=target("copy",pair.getFirst(),"a",1);
            var member=target("story",pair.getLast(),"b",2);
            distinct(List.of(lead,member));
            assertThrows(TeamFailure.class,()->distinct(List.of(lead,target("story",pair.getLast(),"b",1))));
            assertThrows(TeamFailure.class,()->distinct(List.of(lead,target("story",pair.getLast(),"a",2))));
            var views=TeamPlans.views(new TeamScope("0","web","requester","task"),campaign(),List.of(lead,member),false);
            assertEquals("requester".equals(pair.getFirst()),views.getFirst().get("ownedByMe"));
            assertEquals("requester".equals(pair.getLast()),views.getLast().get("ownedByMe"));
        }
    }
    @Test void boundedSearchCannotIgnorePreferenceOrClaimExhaustionMeansNoCandidate() {
        var lead=target("copy","B","a",1); var worker=target("story","C","b",2);
        var rows=Map.of(new Pick("copy","a"),new Ranked(lead,10,1),new Pick("story","b"),new Ranked(worker,10,1));
        var slots=List.of("copy","story");
        assertTrue(search(new Pool(rows,false),slots,List.of(new Pick("copy","unknown")),5).isEmpty());
        assertEquals("TEAM_LIMIT",assertThrows(TeamFailure.class,()->search(new Pool(rows,false),slots,List.of(),1)).code());
        assertEquals(1,search(new Pool(rows,false),slots,List.of(),2).size());
    }
    @Test void canonicalFormIgnoresSetOrderNotSemanticChanges() {
        String prefix="{\"taskVersion\":\"0\",\"requirementRevision\":\"1\",\"planId\":\"p\",\"planDigest\":\""+HASH+"\",\"quoteId\":\"q\",\"assignments\":[";
        String a="{\"slot\":\"copy\",\"agentId\":\"a\"}", b="{\"slot\":\"story\",\"agentId\":\"b\"}";
        var first=TeamRequests.parse("CONFIRM",TeamJson.object(prefix+a+","+b+"]}"));
        var second=TeamRequests.parse("CONFIRM",TeamJson.object(prefix+b+","+a+"]}"));
        assertEquals(TeamJson.digest(first),TeamJson.digest(second));
        assertThrows(TeamFailure.class,()->TeamRequests.parse("CONFIRM",TeamJson.object(prefix+a+","+a+"]}")));
        assertEquals("{\"\ue000\":\"\\u000a\",\"😀\":\"é\"}",TeamJson.canonical(Map.of("😀","é","\ue000","\n")));
    }
    @Test void materialMustBeInLockedCatalogueAtExactRevision() {
        var facts=new TeamMaterials.Facts(0,1,HASH,HASH,List.of(new cn.jia.agent.service.AgentTaskExecutionGrantService.AuthorizedInput(
                "ok",1,"INPUT","text/plain",5,HASH)));
        for (String file:List.of("other-account","ok")) {
            var source=Map.of("slot","brief","fileId",file,"version","1","sha256",file.equals("ok")?"b".repeat(64):HASH);
            assertThrows(TeamFailure.class,()->facts.select(Map.of("taskVersion","0","requirementRevision","1","sources",List.of(source))));
        }
    }
}
