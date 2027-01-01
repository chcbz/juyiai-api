package cn.jia.agent.team.integration;

import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.AgentRuntimeV1InstallationDao;
import cn.jia.agent.dao.impl.AgentCommandRecoveryDaoImpl;
import cn.jia.agent.dao.impl.AgentCommandTransportDaoImpl;
import cn.jia.agent.entity.AgentRawCommandDispatchResult;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.hosting.HostingRentWorkAdmission;
import cn.jia.agent.mapper.*;
import cn.jia.agent.mapper.skill.*;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.agent.position.PositionSkillState;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.service.*;
import cn.jia.agent.skill.*;
import cn.jia.agent.skill.quote.CapabilityQuoteSpec;
import cn.jia.chat.handler.SkillExecutionSessionRegistry;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.economy.service.skill.SkillTradeService;
import cn.jia.task.mapper.ScheduledWorkMapper;
import cn.jia.task.scheduling.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;
import java.util.zip.*;
import static cn.jia.agent.skill.SkillManagementCodec.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Ordinary order supply through SM-C1. Only the publication role, socket and instruction peer
 * are synthetic here. Both phases consume the actual scheduled bytes for the authenticated channel. */
final class ManagedOrderSkill implements AgentManagedSessionLookup {
    private static final String NODE="skill-test-node";
    private final Queue<byte[]> sent=new ArrayDeque<>();
    private final AgentRuntimeAuthenticationService auth;
    private final AgentRuntimeAuthenticationService.Receipt receipt;
    private final String socket;
    private final SkillExecutionSessionRegistry catalog;
    private final Actor actor;
    private final ScheduledWorkStore schedules;
    private final SkillInstallRecoveryService delivery;
    private final SkillAgentVersions versions;
    private final SkillPackagePublicationService publisher;
    private final PositionAuthority.Scope scope;
    private final PositionAuthority.Grant grant;
    final SkillManagementService skills;

    ManagedOrderSkill(Path root,SqlSessionTemplate sql,PlatformTransactionManager manager,FixedTenantAdmissionPolicy partition,
            AgentRuntimeDao rows,AgentRuntimeV1InstallationDao installs,AgentIdentityService identities,HostingRentWorkAdmission hosting,
            SkillTradeService trade,PublishedCapabilityQuoteSpecs specs,SkillAgentVersions versions,AgentRuntimeAuthenticationService auth,
            SkillExecutionSessionRegistry catalog,String socket,AgentRuntimeAuthenticationService.Receipt receipt) throws Exception {
        this.auth=auth;this.receipt=receipt;this.socket=socket;this.catalog=catalog;this.versions=versions;
        actor=new Actor("user-"+receipt.ownerJiacn(),receipt.tenantId(),receipt.clientId(),receipt.ownerJiacn());
        var beans=new DefaultListableBeanFactory();
        var market=sql.getMapper(SkillCatalogMapper.class);var app=sql.getMapper(SkillInstallationMapper.class);
        schedules=new ScheduledWorkStore(sql.getMapper(ScheduledWorkMapper.class),partition,manager);
        var commands=new AgentCommandTransportDaoImpl(sql.getMapper(AgentCommandTransportMapper.class));
        beans.registerSingleton("schedules",schedules);
        beans.registerSingleton("writer",new SkillInstallCommandWriter(commands,partition,beans.getBeanProvider(ScheduleService.class),NODE));
        beans.registerSingleton("packages",new SkillPackages(Files.createDirectory(root.resolve("packages"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))));
        beans.registerSingleton("auth",auth);beans.registerSingleton("socket",this);beans.registerSingleton("catalog",catalog);
        var packages=beans.getBeanProvider(SkillPackages.class);var channel=beans.getBeanProvider(AgentManagedSessionLookup.class);
        var writer=beans.getBeanProvider(SkillInstallCommandWriter.class);
        var positions=mock(PositionSkillService.class);
        when(positions.currentState(any())).thenReturn(PositionSkillState.empty());
        when(positions.read(any())).thenReturn(new PositionSkillService.View(null,null,0,PositionSkillState.empty()));
        var marketplace=new SkillMarketplaceService(market,app,trade,versions,rows,writer,packages,
                beans.getBeanProvider(AgentRuntimeAuthenticationService.class),channel,manager,positions);
        skills=new SkillManagementService(sql.getMapper(SkillManagementMapper.class),market,app,marketplace,trade,versions,rows,
                installs,auth,identities,packages,writer,channel,beans.getBeanProvider(SkillCapabilityLookup.class),manager,hosting,specs,partition);
        var dispatch=new SkillInstallDispatchService(app,market,marketplace,versions,auth,commands,channel,manager);
        dispatch.setManagement(skills);
        delivery=new SkillInstallRecoveryService(sql.getMapper(AgentSkillInstallRecoveryMapper.class),
                new AgentCommandRecoveryDaoImpl(sql.getMapper(AgentCommandRecoveryMapper.class),partition),dispatch,
                manager,partition,beans.getBeanProvider(ScheduleService.class),NODE);
        scope=new PositionAuthority.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        grant=new PositionAuthority.Grant("fixture-appointment",1,1,receipt.agentId(),1,null,true);
        var authority=mock(PositionAuthority.class);
        when(authority.withSkillManagementAuthority(eq(scope),eq(grant),any())).thenAnswer(i->
                new TransactionTemplate(manager).execute(s->((Supplier<?>)i.getArgument(2)).get()));
        publisher=new SkillPackagePublicationService(market,packages,authority,new CapabilityQuotePublication(sql.getMapper(CapabilityQuoteSpecMapper.class)));
    }
    @Override public boolean isReady(String tenant,String client,String agent,SessionFence fence) {
        return receipt.agentId().equals(agent)&&receipt.tenantId().equals(tenant)&&receipt.clientId().equals(client)
                &&new SessionFence(receipt.installationId(),receipt.hostId(),receipt.runtimeInstanceId(),receipt.sessionGeneration()).equals(fence)
                &&auth.isCurrentBinding(socket,tenant,client,actor.ownerJiacn(),agent,receipt.runtimeInstanceId());
    }
    @Override public AgentRawCommandDispatchResult dispatch(String tenant,String client,String agent,SessionFence fence,byte[] wire) {
        assertTrue(isReady(tenant,client,agent,fence));sent.add(wire);return AgentRawCommandDispatchResult.sent(1,1);
    }
    private Map<String,Object> next(String phase,String change) {
        for(var work:schedules.claimDue(NODE,100,60000)) {
            delivery.executeScheduled(new ScheduledInvocation(actor.tenantId(),work.key(),work.claim().revision()));
            assertTrue(schedules.succeed(work));
        }
        assertEquals(1,sent.size());var cmd=object(read(sent.remove(),"Command").get("data"));
        assertEquals(change,cmd.get("skillChangeId"));assertEquals(phase,cmd.get("phase"));
        assertEquals(receipt.installationId(),cmd.get("runtimeInstallationId"));assertEquals(receipt.agentId(),cmd.get("agentId"));
        return cmd;
    }
    private Map<String,Object> result(Map<String,Object> cmd,String prepared) {
        boolean staged=prepared!=null;
        var evidence=map("observedCommandId",cmd.get("commandId"),"phase",cmd.get("phase"),"outcome",staged?"PREPARED":"APPLIED",
                "actual",staged?null:cmd.get("target"),"appliedRevision",staged?"0":cmd.get("skillRevision"),"preparedSha256",prepared,
                "readiness","NOT_EXECUTABLE","reasonCode",null,"observedAt",System.currentTimeMillis());
        var data=map("schemaVersion",2,"resultType","SKILL_CHANGE_RESULT","executionRuntimeInstanceId",receipt.runtimeInstanceId(),"evidence",evidence);
        for(String key:List.of("skillChangeId","commandId","agentId","runtimeInstallationId","attempt","fencingToken","deliveryEpoch","skillRevision"))
            data.put(key,cmd.get(key));
        data.put("resultSha256",hash("cyf.skill.result.v2",data));
        return map("protocolVersion",1,"requestId","req-result","messageType","work.result","messageId","result_"+UUID.randomUUID(),"data",data);
    }
    SkillCapabilityLookup.RuntimeSkill install(CapabilityQuoteSpec spec) throws Exception {
        var bytes=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("SKILL.md"));
            zip.write("---\nname: rec-skill\ndescription: compare notices\nmetadata:\n  version: \"1.0.0\"\n---\nList the changes.\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] archive=bytes.toByteArray();String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive));
        var offer=new SkillPackagePublicationService.Publish("sp_notice","spv_notice_1","通知核对","对照两份通知，列出变更事项",
                "rec-skill","1.0.0",0L,"NONE","[]",digest,null,0,null,false,List.of(spec));
        assertEquals("PUBLISHED",publisher.publish(scope,grant,offer,archive).disposition());
        String agent=receipt.agentId();var proof=auth.currentRegisteredProof(actor.tenantId(),actor.clientId(),agent);
        var data=map("action","INSTALL","agentId",agent,"skillKey",offer.skillKey(),"sourceSkillInstallationId",null,
                "targetProductVersionId",offer.productVersionId(),"expectedAgentVersion",Long.toString(versions.readOwned(actor,agent)),
                "expectedSkillRevision","0","approvedPermissions",List.of());
        var quote=skills.quote(actor,"install-quote",data,false);
        var create=new LinkedHashMap<>(data);create.remove("agentId");create.put("quoteId",quote.get("quoteId"));create.put("expectedPrice",quote.get("price"));
        var change=skills.create(actor,agent,"install-order","request-create",create,false);
        String id=text(change,"skillChangeId");var cmd=next("PREPARE",id);var target=object(cmd.get("target"));
        String installation=text(target,"skillInstallationId");var downloaded=new ByteArrayOutputStream();
        skills.writePackage(proof,installation,length->downloaded);assertArrayEquals(archive,downloaded.toByteArray());
        assertEquals(digest,target.get("packageSha256"));assertEquals(offer.productVersionId(),target.get("productVersionId"));
        String prepared=hash("cyf.skill.prepared.v1",map("skillChangeId",id,"attempt",cmd.get("attempt"),"source",cmd.get("source"),
                "target",target,"approvedPermissionsSha256",cmd.get("approvedPermissionsSha256")));
        skills.result(proof,result(cmd,prepared));var activate=next("ACTIVATE",id);
        assertEquals(prepared,activate.get("preparedSha256"));assertEquals(target,activate.get("target"));
        var applied=result(activate,null);var reply=skills.result(proof,applied);assertEquals(reply,skills.result(proof,applied));
        assertTrue(skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).isEmpty());
        var fact=new SkillCapabilityLookup.RuntimeSkill(text(activate,"skillKey"),text(target,"skillVersion"),digest,text(target,"manifestSha256"),
                null,SkillCapabilityLookup.Readiness.NOT_EXECUTABLE,null,null,null,installation,text(target,"productVersionId"),
                text(target,"kind"),text(activate,"skillRevision"),Boolean.TRUE.equals(activate.get("desiredEnabled")),System.currentTimeMillis());
        InstalledPurposeHttpFixture.register(catalog,auth,socket,receipt,fact);skills.capabilitiesChanged(proof);
        assertEquals("SUCCEEDED",skills.change(actor,agent,id).get("status"));
        var capability=new SkillManagementService.QuoteCapability(spec.capabilityId(),spec.version(),spec.specSha(),
                fact.skillKey(),fact.skillVersion(),digest,installation);
        assertEquals(Set.of(capability),skills.quoteCapabilities(new SkillCapabilityLookup.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn(),agent),
                receipt.installationId(),receipt.hostId()));
        return fact;
    }
}
