package cn.jia.agent.position;
import static cn.jia.agent.position.PositionSkillState.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
class PositionWakeTest {
    private Installation item(String id,String agent,InstallState state){
        return new Installation(id,agent,1L,"skill",false,true,1L,state,null,null,null,null,null,null);
    }
    @Test void changedPendingTargetsOnlyOnce(){
        var old=item("old","other",InstallState.INSTALL_PENDING);
        var before=new PositionSkillState(1,Map.of(),Map.of(),Map.of(),Map.of("old",old));
        var next=new PositionSkillState(1,Map.of(),Map.of(),Map.of(),Map.of("old",old,
                "1",item("1","a",InstallState.INSTALL_PENDING),"2",item("2","a",InstallState.INSTALL_PENDING),
                "3",item("3","b",InstallState.REMOVE_PENDING),"4",item("4","c",InstallState.INSTALLED)));
        assertEquals(Set.of("a","b"),PositionSkillService.pendingChanges(before,next));
        assertEquals(Set.of(),PositionSkillService.pendingChanges(next,next));
    }
}
