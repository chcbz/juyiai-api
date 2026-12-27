package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.agent.team.TeamPlan;
import cn.jia.agent.team.TeamPlan.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatchGraphTest {
    private Node node(String id,String... parents) {
        return new Node(id,"slot",id.equals("merge")?"FINAL":"WORK",List.of(),
                Arrays.stream(parents).map(p->new Edge(p,"port")).toList(),List.of("port"));
    }
    private final TeamPlan plan=new TeamPlan("plan-1","draft:1",2,List.of(),List.of(),
            List.of(node("merge","z","b"),node("z","a"),node("a"),node("b")));
    @Test void questionOrFailureOnlyBlocksDescendants() {
        assertEquals(Set.of("a","z","merge"),DispatchGraph.closure(plan,List.of("a")));
        assertEquals(Set.of("merge"),DispatchGraph.closure(plan,List.of("merge")));
        assertEquals(Set.of("a","b","z","merge"),DispatchGraph.closure(plan,List.of("b","a")));
        assertThrows(TeamFailure.class,()->DispatchGraph.closure(plan,List.of("foreign")));
    }
    @Test void longestPathThenReadyTimeThenStableId() {
        assertEquals(List.of("a","z","b","merge"),DispatchGraph.order(plan,Map.of("a",9L,"b",4L,"z",3L,"merge",1L)));
        assertEquals(List.of("b","z"),DispatchGraph.order(plan,Map.of("z",4L,"b",4L)));
    }
}
