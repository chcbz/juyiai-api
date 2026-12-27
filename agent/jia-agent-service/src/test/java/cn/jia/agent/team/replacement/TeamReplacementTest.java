package cn.jia.agent.service.impl.team.replacement;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TeamReplacementTest {
    private static Quote quote(String who,long copy,long story) {
        return new Quote("q","d","f",0,100,List.of(
            new Line(new Member("copy","a","provider",1),"first",copy,0,copy),
            new Line(new Member("story",who,"provider",2),"second",story,0,story)),copy+story,0,"alloc");
    }
    @Test void noPriceChangeEvenWithOffsettingLinesAndContributionTakesPrecedence() {
        var old=quote("b",101,59);
        assertEquals("CONFIRMABLE",SwapRules.disposition(old,quote("c",101,59),false));
        for (var next:List.of(quote("c",101,58),quote("c",101,60),quote("c",100,60))) {
            assertEquals("NEW_ORDER_REQUIRED",SwapRules.disposition(old,next,false));
            assertEquals("MANUAL_REVIEW",SwapRules.disposition(old,next,true));
        }
        assertEquals("MANUAL_REVIEW",SwapRules.disposition(old,quote("c",101,59),true));
    }
    @Test void allFailedSlotsIncludingLeadOnlyOnce() {
        var plan=TeamTemplates.resolve("campaign:1",List.of("shots","social")).compile(Map.of("copy","a","story","b"),
            List.of(new TeamPlan.Source("brief","f","1","a".repeat(64),20)),2);
        assertEquals(List.of("copy","story"),SwapRules.slots(plan,List.of("shots","social")));
        assertEquals(List.of("copy"),SwapRules.slots(plan,List.of("merge")));
        assertThrows(TeamFailure.class,()->SwapRules.slots(plan,List.of("shots","shots")));
    }
    private static Target actor(String slot,String agent,long id) {
        return new Target(slot,new Executor("0","client","owner-"+agent,agent,id),3,"v1","a".repeat(64),agent,false);
    }
    private static Current current(boolean enabled,int used,String mode,List<String> locked,Target alternate) {
        var plan=TeamTemplates.resolve("campaign:1",List.of("shots","social")).compile(Map.of("copy","a","story","b"),
                List.of(new TeamPlan.Source("brief","file","7","a".repeat(64),10)),2);
        var policy=Map.<String,Object>of("enabled",true,"maxChanges",2,"lockedSlots",locked,"expiresAtMs","999",
                "alternates",List.of(Map.of("slot",alternate.slot(),"agentId",alternate.executor().agentId())));
        var f=new Frozen("plan","digest",plan,mode,"policy","payer",1,1,"req","cat","bindings","auth",policy,
                List.of(actor("copy","a",1),actor("story","b",2)),List.of(alternate),quote("b",101,59),"");
        var run=new Run("plan",1,2,"team1_grant",1,3,8,false,true,enabled,used,1,"hold",1,"alloc","HELD","FAILED",0);
        return new Current(new TeamScope("0","client","buyer","task"),run,f,
                List.of(new NodeRef("social","w1","",0),new NodeRef("shots","w2","1",0),new NodeRef("merge","w3","",0)));
    }
    @Test void exactGrantNotAgentIdAndNoInheritedAuthorityOnExpandedDisclosure() {
        var alt=actor("story","c",3); var c=current(true,0,"MANUAL",List.of(),alt);
        assertTrue(SwapRules.authorized(c,alt,1));
        assertTrue(SwapRules.access(c,List.of(alt),1).isEmpty());
        assertFalse(SwapRules.authorized(c,actor("story","c",4),1));
        assertFalse(SwapRules.authorized(c,alt,999));
        assertFalse(SwapRules.authorized(current(false,0,"MANUAL",List.of(),alt),alt,1));
        assertFalse(SwapRules.authorized(current(true,2,"MANUAL",List.of(),alt),alt,1));
        assertFalse(SwapRules.authorized(current(true,0,"MANUAL",List.of("story"),alt),alt,1));
        var other=actor("story","d",4);
        assertEquals(List.of(new SwapRules.Access("story","d","brief","7","READ")),SwapRules.access(c,List.of(other),1));
        assertEquals(false,SwapRules.successor(c,List.of(c.frozen().target("copy"),other),true,2,1).rules().get("enabled"));
    }
    @Test void delegatedLeadCannotAutomaticallyInheritDrafts() {
        var alt=actor("copy","c",3); var c=current(true,0,"DELEGATED",List.of(),alt);
        assertFalse(SwapRules.authorized(c,alt,1));
        var changes=SwapRules.access(c,List.of(alt),1);
        assertEquals(3,changes.size());
        assertTrue(changes.contains(new SwapRules.Access("copy","c","shots:timeline","1","RECEIVE")));
        assertNotEquals(SwapRules.commitment(c,c.frozen(),List.of("social"),changes,"change","CONFIRMABLE"),
                SwapRules.commitment(c,c.frozen(),List.of("social"),List.of(),"change","CONFIRMABLE"));
    }
}
