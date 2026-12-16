package cn.jia.agent.api;

import cn.jia.agent.mapper.PrivateToolCallReceiptMapper;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.RuntimeScope;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillExecutionService.DraftLimit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateDraftLimitTest {
    final String code="t_"+"a".repeat(22);
    final QuickToolMapper tools=mock(QuickToolMapper.class);
    final QuickToolMapper.Owner owner=new QuickToolMapper.Owner("t","c","owner");
    final Map<String,Object> original=Map.of("operation","idea","title","清单","description","原文");
    final String json=SkillCanonicalJson.write(original);
    final String sha=PublishedToolOrders.draftSha(code,1,json);
    final DraftLimit edit=new DraftLimit(code,1,sha,"原文\n周末出发");
    final Map<String,Object> next=Map.of("operation","idea","title","清单","description",edit.description());
    final Map<String,Object> payload=Map.of("op","edit","code",code,"revision",1,"document",next);
    final RunningExecutionEndpoint.Call<ExecutionQuickToolsController.Input> call=new RunningExecutionEndpoint.Call<>(
            new RuntimeScope("t","c","owner","agent","instance"),"exec","run",null,"a".repeat(64),null,null);
    final PrivateToolCallReceiptMapper receipts=mock(PrivateToolCallReceiptMapper.class);
    final QuickToolLifecycle life=mock(QuickToolLifecycle.class);
    final ExecutionQuickToolsController controller=new ExecutionQuickToolsController(null,tools,null,new PrivateToolCallReceipts(receipts),null,life);
    Object run(String verb,Map<String,Object> p){return controller.restricted(call,owner,edit,verb,p);}
    @Test void absentOnlyForOrdinaryAndNeverInferredFromUserText(){
        assertNull(DraftLimit.fromSnapshot(Map.of("parameters",Map.of("privateDraftLimit",payload))));
        var raw=new HashMap<String,Object>(Map.of("code",code,"revision","1","draftSha",sha,"intent","DISCUSS"));
        var snapshot=Map.<String,Object>of("privateDraftLimit",raw);
        assertNull(DraftLimit.fromSnapshot(snapshot).description());
        raw.put("description",edit.description());assertThrows(IllegalArgumentException.class,()->DraftLimit.fromSnapshot(snapshot));
        raw.put("intent","EDIT_DESCRIPTION");assertEquals(edit,DraftLimit.fromSnapshot(snapshot));
        for(Object v:List.of(1,"01","9223372036854775808")){raw.put("revision",v);assertThrows(IllegalArgumentException.class,()->DraftLimit.fromSnapshot(snapshot));}
        var invalid=new HashMap<String,Object>();invalid.put("privateDraftLimit",null);
        assertThrows(IllegalArgumentException.class,()->DraftLimit.fromSnapshot(invalid));
    }
    @Test void restrictedReadsAndActionsNeverEscape(){
        for(Map<String,Object> p:List.<Map<String,Object>>of(Map.of(),Map.of("code","another"),Map.of("code",code,"format","wxacode"),Map.of("format","capabilities")))
            assertThrows(PositionSkillException.class,()->run("lookup",p));
        for(var op:List.of("create","publish","withdraw","delete")){
            var p=new HashMap<>(payload);p.put("op",op);assertThrows(PositionSkillException.class,()->run("commit",p));
        }
        for(Object rev:List.of(2,"1",1.0)){var p=new HashMap<>(payload);p.put("revision",rev);assertThrows(PositionSkillException.class,()->run("commit",p));}
        var discuss=new DraftLimit(code,1,sha,null);
        assertThrows(PositionSkillException.class,()->controller.restricted(call,owner,discuss,"commit",payload));
        verifyNoInteractions(tools,life,receipts);
    }
    @Test void staleOrChangedTargetsAndUnapprovedDiffsCannotWrite(){
        var live=new QuickToolMapper.Draft(code,1,json,false,false);
        when(tools.lockOwnedDraft(owner,code)).thenReturn(null,new QuickToolMapper.Draft(code,2,json,false,false),
                new QuickToolMapper.Draft(code,1,json+" ",false,false),live);
        for(int i=0;i<3;i++)assertThrows(PositionSkillException.class,()->run("commit",payload));
        assertEquals(live,run("lookup",Map.of("code",code)));
        for(String key:List.of("title","priceWen","execution","files","description")){
            var doc=new HashMap<>(next);doc.put(key,"change");var p=new HashMap<>(payload);p.put("document",doc);
            assertThrows(PositionSkillException.class,()->run("commit",p));
        }
        verifyNoInteractions(life);verify(receipts,never()).insert(any(),any(),anyLong());
    }
    @Test void oneWriteAndReceiptReplayEvenAfterVersionAdvances(){
        var key=RunningExecutionEndpoint.receiptKey(call,"private-draft-edit-v1");
        var saved=new HashMap<PrivateToolCallReceiptMapper.Key,PrivateToolCallReceiptMapper.Receipt>();
        when(receipts.lock(key)).thenAnswer(i->saved.get(key));when(receipts.find(key)).thenAnswer(i->saved.get(key));
        when(receipts.insert(eq(key),any(),anyLong())).thenAnswer(i->saved.putIfAbsent(key,i.getArgument(1))==null?1:0);
        when(tools.lockOwnedDraft(owner,code)).thenReturn(new QuickToolMapper.Draft(code,1,json,false,false));
        when(life.editBasics(owner,code,1,"清单",edit.description())).thenReturn(new QuickToolMapper.AuthorDraft(2,SkillCanonicalJson.write(next),false,false,false));
        assertThrows(PositionSkillException.class,()->run("receipt",payload));
        for(var verb:List.of("commit","commit","receipt"))assertEquals("2",((Map<?,?>)run(verb,payload)).get("revision").toString());
        var changed=new HashMap<>(payload);changed.put("document",Map.of("description",edit.description()));
        assertThrows(PositionSkillException.class,()->run("commit",changed));
        verify(tools).lockOwnedDraft(owner,code);verify(life).editBasics(owner,code,1,"清单",edit.description());
        verifyNoMoreInteractions(tools,life);
    }
}
