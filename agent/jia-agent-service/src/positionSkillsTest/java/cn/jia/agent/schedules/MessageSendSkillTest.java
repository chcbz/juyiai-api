package cn.jia.agent.schedules;

import cn.jia.agent.entity.skill.SkillManagedStateEntity;
import cn.jia.agent.mapper.MessageSendMapper;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.messaging.MessageSendSkill.*;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import java.util.List;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MessageSendSkillTest {
    final InstalledSkillDescriptorLookup installed=mock(InstalledSkillDescriptorLookup.class);
    final SkillManagementMapper managed=mock(SkillManagementMapper.class);
    final MessageSendMapper rows=mock(MessageSendMapper.class);
    final MessageSendSkill skill=new MessageSendSkill(installed,managed,rows,true);
    final Proof proof=new Proof(new AgentRuntimeAuthentication.Scope("t","c","me","a","rt"),"runtime","host",1,"token",1,1);
    final Scope scope=new Scope("t","c","me","a");
    final String sha="f".repeat(64), account="test@example.org";
    final Selection selected=new Selection("runtime","host","install",sha);
    final Message msg=new Message("EMAIL","home","通知","内容");
    final SkillManagedStateEntity state=new SkillManagedStateEntity().setDesiredEnabled(true).setAdmissionEnabled(false).setActiveInstallationId("install");
    @BeforeEach void setup(){
        when(managed.lockState("t","c","a","message-send")).thenReturn(state);
        var descriptor=new InstalledSkillDescriptorLookup.Descriptor("message-send","2.0.0","install",sha,null,null,"runtime","host",null,true);
        when(installed.readCurrent(scope)).thenReturn(new InstalledSkillDescriptorLookup.Snapshot(List.of(descriptor)));
    }
    void grant(boolean scheduled){
        when(rows.grant(eq(scope),eq("install"),eq(sha),eq("EMAIL"),eq(scheduled?account:"home"),eq(scheduled),anyLong()))
                .thenReturn(new MessageSendMapper.Grant("g",account,Long.MAX_VALUE));
        when(rows.consume(eq("g"),anyLong())).thenReturn(1);
        when(rows.begin(anyString(),anyString(),eq("g"),anyLong(),eq(scheduled),anyString(),anyString(),anyString(),anyLong())).thenAnswer(i->{
            String op=i.getArgument(0);
            when(rows.receipt(op)).thenReturn(new MessageSendMapper.Receipt(i.getArgument(1),"QUEUED"));
            var pending=new MessageSendMapper.Pending(op,"EMAIL",account,i.getArgument(6),i.getArgument(7),i.getArgument(8),i.getArgument(5));
            when(rows.next(eq(scope),eq("install"),eq(sha),eq(scheduled?null:op),anyLong())).thenReturn(pending,(MessageSendMapper.Pending)null);
            return 1;
        });
    }
    @Test void smsCannotClaimAnOutboundMessage(){
        var sms=new Message("SMS","home","通知","内容");
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"exec",selected,sms,false));
        verify(rows,never()).consume(any(),anyLong());
    }
    @Test void oneClaimWithSessionBoundAcknowledgmentAndNoReplay(){
        grant(false);
        var first=skill.execution(scope,"exec",selected,msg,false);
        assertEquals("QUEUED",first.status());
        assertEquals(first,skill.execution(scope,"exec",selected,msg,false));
        assertEquals(first,skill.execution(scope,"exec",selected,msg,true));
        verify(rows).consume(eq("g"),anyLong());
        assertTrue(skill.take(proof,"install",sha,null).isEmpty());
        var captor=org.mockito.ArgumentCaptor.forClass(String.class);
        when(rows.take(eq(first.operation()),captor.capture(),anyLong())).thenReturn(1);
        var ticket=skill.take(proof,"install",sha,first.operation()).getFirst();
        assertEquals(account,ticket.account());assertEquals(msg.content(),ticket.content());
        assertFalse(ticket.toString().contains(account));
        assertTrue(skill.take(proof,"install",sha,first.operation()).isEmpty());
        when(rows.finish(eq(first.operation()),eq(captor.getValue()),eq("ACCEPTED"),anyLong())).thenReturn(1,0);
        var changed=new Proof(proof.scope(),"runtime","host",2,"other",1,1);
        assertThrows(PositionSkillException.class,()->skill.finish(changed,first.operation(),ticket.claim(),"ACCEPTED"));
        assertEquals("ACCEPTED",skill.finish(proof,first.operation(),ticket.claim(),"ACCEPTED").status());
        assertThrows(PositionSkillException.class,()->skill.finish(proof,first.operation(),ticket.claim(),"ACCEPTED"));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"exec",selected,new Message("EMAIL","home","变化","内容"),false));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"exec",selected,new Message("EMAIL","home","变化","内容"),true));
    }
    @Test void wrongInstallationMissingGrantAndRateLimitNeverSend(){
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",new Selection("runtime","host","old",sha),msg,false));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,true));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        grant(false);when(rows.consume(eq("g"),anyLong())).thenReturn(0);
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        state.setPendingChangeId("revoking");
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        verify(rows,never()).begin(any(),any(),any(),anyLong(),anyBoolean(),any(),any(),any(),anyLong());
    }
    @Test void taskActionRequiresDistinctPermissionAndNeverResends(){
        grant(false);
        var message=new Message("EMAIL",account,"报告","成果");
        assertThrows(PositionSkillException.class,()->skill.taskResult(scope,"order",message,Long.MAX_VALUE));
        grant(true);
        var result=skill.taskResult(scope,"order",message,Long.MAX_VALUE);
        assertEquals("QUEUED",result.status());
        assertTrue(skill.take(proof,"install",sha,result.operation()).isEmpty());
        assertThrows(PositionSkillException.class,()->skill.take(proof,"old",sha,null));
        when(rows.take(eq(result.operation()),any(),anyLong())).thenReturn(1);
        assertEquals(account,skill.take(proof,"install",sha,null).getFirst().account());
        assertTrue(skill.take(proof,"install",sha,null).isEmpty());
        state.setDesiredEnabled(false);
        assertThrows(PositionSkillException.class,()->skill.taskResult(scope,"other",message,Long.MAX_VALUE));
    }
    @Test void expiredUnconfiguredAndInvalidInputDoNotConsumeGrant(){
        assertEquals("EXPIRED",skill.taskResult(scope,"k",msg,1).status());
        assertEquals("UNCONFIGURED",new MessageSendSkill(installed,managed,rows,false).execution(scope,"e",selected,msg,false).status());
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,new Message("EMAIL","home","a\r\nb","body"),false));
        verify(rows,never()).consume(any(),anyLong());
    }
}
