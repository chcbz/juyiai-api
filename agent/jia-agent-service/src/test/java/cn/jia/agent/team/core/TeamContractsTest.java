package cn.jia.agent.team.core;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.dao.PersonalWorkspaceDao;
import cn.jia.agent.dao.PersonalWorkspaceTaskLinkDao;
import cn.jia.agent.entity.PersonalWorkspaceFileEntity;
import cn.jia.agent.entity.PersonalWorkspaceVersionEntity;
import static org.mockito.Mockito.*;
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
    @Test void shortlistRanksOnlyEligibleUnreservedPeopleAndPreservesExplicitSelections() {
        var rows=new TreeMap<Pick,Ranked>();
        for (int i=0;i<12;i++) for (var slot:List.of("copy","story")) {
            String id="agent-"+i;
            rows.put(new Pick(slot,id),new Ranked(target(slot,"B",id,10+i),i/2,i%2));
        }
        var pool=new Pool(rows,false);
        var slots=List.of("copy","story");
        var all=pool.recommended(slots,List.of(),List.of());
        assertTrue(all.truncated());
        assertEquals(16,all.rows().size());
        assertEquals(56,search(all,slots,List.of(),72).size()); // Eight choices each, never the same binding twice.
        var pinned=List.of(new Pick("copy","agent-0"));
        var spare=List.of(new Pick("story","agent-10"));
        var selected=pool.recommended(slots,pinned,spare);
        assertEquals(10,selected.rows().size()); // Original preference and alternate plus eight automatic choices.
        var matches=search(selected,slots,pinned,spare,9);
        assertEquals(8,matches.size());
        assertTrue(matches.stream().allMatch(m->m.targets().getFirst().executor().agentId().equals("agent-0")));
        assertEquals(List.of("agent-11","agent-8","agent-9","agent-6","agent-7","agent-4","agent-5","agent-2"),
                matches.stream().map(m->m.targets().getLast().executor().agentId()).toList());
        assertEquals(24,pool.rows().size());
    }
    @Test void bestBandMatchesExhaustiveOrderingWithTiesPinsAndSharedBindings() {
        var random=new Random(1927);
        for (int trial=0;trial<180;trial++) {
            var slots=List.of("first","second","third","fourth").subList(0,2+trial%3);
            var rows=new TreeMap<Pick,Ranked>();
            for (String slot:slots) for (int i=0;i<6;i++) {
                if (i>0 && random.nextBoolean()) continue;
                String id="agent-"+i;
                var candidate=target(slot,"owner-"+i,id,i==5?1:i+1);
                rows.put(new Pick(slot,id),new Ranked(candidate,random.nextInt(4),random.nextInt(3)));
            }
            List<Pick> pins=trial%4==0?List.of(new Pick("first","agent-0")):List.of();
            List<Pick> spares=trial%5==1?List.of(new Pick("second","agent-0")):List.of();
            var pool=new Pool(rows,false).recommended(slots,pins,spares);
            var all=search(pool,slots,pins,spares,2000);
            var expected=all.stream().takeWhile(m->m.quality()==all.getFirst().quality()).toList();
            assertEquals(expected,bestRecommendations(pool,slots,pins,spares,2000),"trial "+trial);
        }
    }
    @Test void anEarlyCompleteTeamCannotHideABetterTeamOrAnUnsearchedTie() {
        var slots=List.of("copy","story");
        var rows=new TreeMap<Pick,Ranked>();
        for (int i=0;i<8;i++) for (String slot:slots) {
            String id="agent-"+i;
            int quality=i==0?Integer.MAX_VALUE:slot.equals("copy")?100-i:10-i;
            rows.put(new Pick(slot,id),new Ranked(target(slot,"owner",id,i+1),quality,0));
        }
        var pool=new Pool(rows,false);
        assertEquals("TEAM_LIMIT",assertThrows(TeamFailure.class,()->search(pool,slots,List.of(),50)).code());
        var best=bestRecommendations(pool,slots,List.of(),List.of(),50);
        assertEquals(1,best.size());
        assertEquals((long)Integer.MAX_VALUE+99,best.getFirst().quality());
        assertEquals(List.of(new Pick("copy","agent-1"),new Pick("story","agent-0")),picks(best.getFirst().targets()));
        rows.replaceAll((pick,row)->new Ranked(row.target(),0,0));
        assertEquals("TEAM_LIMIT",assertThrows(TeamFailure.class,()->bestRecommendations(pool,slots,List.of(),List.of(),50)).code());
        var ties=bestRecommendations(pool,slots,List.of(),List.of(),72);
        assertEquals(56,ties.size());
        assertEquals(search(pool,slots,List.of(),72),ties);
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
    @Test void sharedWireRejectsAmbiguousOrCoercedValuesAndPreservesFailureCodes() {
        for (String raw:List.of("{\"a\":1,\"a\":2}","{} {}","{\"a\":1.2}","{\"a\":\"\\ud800\"}")) {
            var error=assertThrows(TeamPortException.class,()->TeamJson.object(raw));
            assertEquals(400,error.status());
            assertEquals("TEAM_INVALID",error.code());
        }
        for (Object value:List.of(1,"01","+1"," 1","9223372036854775808")) {
            var field=Map.of("v",value);
            assertThrows(TeamFailure.class,()->TeamFields.decimal(field,"v"));
            assertThrows(TeamFailure.class,()->TeamRequests.decimal(field,"v"));
        }
        assertEquals(Long.MAX_VALUE,TeamFields.decimal(Map.of("v","9223372036854775807"),"v"));
        assertEquals(503,assertThrows(TeamPortException.class,()->TeamJson.read("{} []",Map.class)).status());
    }
    @Test void activeNodeCannotOpenSiblingAndFinalDoesNotReopenEitherSource() {
        var workspace=mock(PersonalWorkspaceDao.class); var links=mock(PersonalWorkspaceTaskLinkDao.class);
        var materials=new TeamMaterials(null,null,workspace,links);
        var scope=new TeamScope("0","web","buyer","task");
        var plan=TeamTemplates.resolve("notice:1",List.of("basis","notice")).compile(Map.of("base","a","change","b"),
                List.of(new TeamPlan.Source("base","first","1",HASH,7),new TeamPlan.Source("change","second","2",HASH,10)),2);
        materials.requireInputs(scope,plan,"merge");
        verifyNoInteractions(workspace,links);
        var file=new PersonalWorkspaceFileEntity().setFileId("first").setOwnerJiacn("buyer").setState("ACTIVE")
                .setSourceKind("UPLOAD").setOriginKind("USER_UPLOAD");
        file.setTenantId("0");file.setClientId("web");
        var version=new PersonalWorkspaceVersionEntity().setFileId("first").setOwnerJiacn("buyer").setVersion(1)
                .setByteLength(7L).setContentHash(HASH).setContentMimeType("text/plain");
        version.setTenantId("0");version.setClientId("web");
        when(workspace.lockFile("0","web","buyer","first")).thenReturn(file);
        when(workspace.findVersion("0","web","buyer","first",1)).thenReturn(version);
        when(links.hasActiveExecutionInputLink("0","web","buyer","task","first",1)).thenReturn(true,false);
        materials.requireInputs(scope,plan,"base");
        verify(workspace,never()).lockFile("0","web","buyer","second");
        assertThrows(TeamFailure.class,()->materials.requireInputs(scope,plan,"base"));
        file.setOriginKind("AGENT_DELIVERY");
        assertThrows(TeamFailure.class,()->materials.requireInputs(scope,plan,"base"));
        verify(workspace,times(1)).findVersion("0","web","buyer","first",1);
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
