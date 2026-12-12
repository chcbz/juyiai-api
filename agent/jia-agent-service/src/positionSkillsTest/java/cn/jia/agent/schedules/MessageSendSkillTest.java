package cn.jia.agent.schedules;

import cn.jia.agent.entity.skill.SkillManagedStateEntity;
import cn.jia.agent.mapper.MessageSendMapper;
import cn.jia.agent.mapper.ToolScheduleMapper.Pending;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.messaging.MessageSendSkill.*;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.sms.service.MessageTransport;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MessageSendSkillTest {
    final InstalledSkillDescriptorLookup installed=mock(InstalledSkillDescriptorLookup.class);
    final SkillManagementMapper managed=mock(SkillManagementMapper.class);
    final MessageSendMapper rows=mock(MessageSendMapper.class);
    final MessageTransport transport=mock(MessageTransport.class);
    final ObjectProvider<MessageTransport> provider=mock(ObjectProvider.class);
    final MessageSendSkill skill=new MessageSendSkill(installed,managed,rows,provider);
    final Scope scope=new Scope("t","c","me","a");
    final String sha="f".repeat(64), account="test@example.org";
    final Selection selected=new Selection("runtime","host","install",sha);
    final Message msg=new Message("EMAIL","home","通知","内容");
    final SkillManagedStateEntity state=new SkillManagedStateEntity().setDesiredEnabled(true).setAdmissionEnabled(false).setActiveInstallationId("install");
    @BeforeEach void setup(){
        when(managed.lockState("t","c","a","message-send")).thenReturn(state);
        var descriptor=new InstalledSkillDescriptorLookup.Descriptor("message-send","1.0.0","install",sha,null,null,"runtime","host",null,true);
        when(installed.readCurrent(scope)).thenReturn(new InstalledSkillDescriptorLookup.Snapshot(List.of(descriptor)));
        when(provider.getIfAvailable()).thenReturn(transport);when(provider.getObject()).thenReturn(transport);
        when(transport.configured("EMAIL")).thenReturn(true);
    }
    void grant(boolean scheduled){
        when(rows.grant(eq(scope),eq("install"),eq(sha),eq("EMAIL"),eq(scheduled?account:"home"),eq(scheduled),anyLong()))
                .thenReturn(new MessageSendMapper.Grant("g",account,Long.MAX_VALUE));
        when(rows.consume(eq("g"),anyLong())).thenReturn(1);
        when(rows.begin(anyString(),anyString(),eq("g"),anyLong())).thenAnswer(i->{
            when(rows.receipt(i.getArgument(0))).thenReturn(new MessageSendMapper.Receipt(i.getArgument(1),"SENDING"));return 1;
        });
        when(rows.finish(anyString(),anyString(),anyLong())).thenReturn(1);
    }
    @Test void oneCommittedClaimAndNoReplayOfAmbiguousDelivery(){
        grant(false);
        when(transport.send(anyString(),eq("EMAIL"),eq(account),eq("通知"),eq("内容"),anyLong())).thenThrow(new IllegalStateException());
        var attempt=skill.execution(scope,"exec",selected,msg,false);
        verify(transport,never()).send(any(),any(),any(),any(),any(),anyLong());
        var first=skill.dispatch(attempt);assertEquals("UNKNOWN",first.status());
        verify(rows).finish(eq(first.operation()),eq("UNKNOWN"),anyLong());
        skill.dispatch(attempt);skill.dispatch(skill.execution(scope,"exec",selected,msg,false));
        assertEquals("SENDING",skill.dispatch(skill.execution(scope,"exec",selected,msg,true)).status());
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"exec",selected,new Message("EMAIL","home","变化","内容"),false));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"exec",selected,new Message("EMAIL","home","变化","内容"),true));
        verify(transport,times(1)).send(any(),any(),any(),any(),any(),anyLong());
    }
    @Test void wrongInstallationMissingGrantAndRateLimitNeverSend(){
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",new Selection("runtime","host","old",sha),msg,false));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,true));
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        grant(false);when(rows.consume(eq("g"),anyLong())).thenReturn(0);
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        state.setPendingChangeId("revoking");
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,msg,false));
        verify(rows,never()).begin(any(),any(),any(),anyLong());
    }
    @Test void scheduledPathUsesSameActionButNotInteractiveGrant(){
        grant(false);
        var wrapper=new ScheduleDelivery(skill,"contact");
        var owner=new OwnerScope("t","c","me");
        var p=new Pending("me","a","EMAIL",account,"2099-12-31",System.currentTimeMillis(),"task","payer","code",sha,"role","报告");
        assertEquals("NO_GRANT",wrapper.deliver(owner,"id",p,"成果"));
        grant(true);
        when(transport.send(anyString(),eq("EMAIL"),eq(account),eq("报告"),eq("成果"),anyLong())).thenReturn(MessageTransport.Outcome.ACCEPTED);
        assertEquals("ACCEPTED",wrapper.deliver(owner,"id",p,"成果"));
        state.setDesiredEnabled(false);assertEquals("SKILL_REQUIRED",wrapper.deliver(owner,"id",p,"成果"));
    }
    @Test void expiredUnconfiguredAndInvalidInputDoNotConsumeGrant(){
        assertEquals("EXPIRED",skill.dispatch(skill.scheduled(scope,"k",msg,1)).status());
        assertEquals("UNCONFIGURED",skill.dispatch(skill.execution(scope,"e",selected,new Message("WECHAT","home","标题","内容"),false)).status());
        assertThrows(PositionSkillException.class,()->skill.execution(scope,"e",selected,new Message("EMAIL","home","a\r\nb","body"),false));
        verify(rows,never()).consume(any(),anyLong());
    }
}
