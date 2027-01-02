package cn.jia.agent.team.integration;

import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.AgentRuntimeV1InstallationDao;
import cn.jia.agent.dao.impl.AgentCommandRecoveryDaoImpl;
import cn.jia.agent.dao.impl.AgentCommandTransportDaoImpl;
import cn.jia.agent.entity.AgentRuntimeV1SessionResponse;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.hosting.HostingRentWorkAdmission;
import cn.jia.agent.mapper.*;
import cn.jia.agent.mapper.skill.*;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.agent.position.PositionSkillStore;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.service.AgentManagedSessionLookup.SessionFence;
import cn.jia.agent.service.*;
import cn.jia.agent.skill.*;
import cn.jia.agent.skill.quote.CapabilityQuoteSpec;
import cn.jia.agent.skill.quote.MeasuredCostProfile;
import cn.jia.chat.handler.AgentWebSocketHandler;
import cn.jia.chat.handler.SkillExecutionSessionRegistry;
import cn.jia.chat.handler.SkillManagementNodePeer;
import cn.jia.chat.service.SkillManagedSessionAdapter;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.economy.service.skill.SkillTradeService;
import cn.jia.task.mapper.ScheduledWorkMapper;
import cn.jia.task.scheduling.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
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

/** Ordinary order supply through SM-C1. Publication authority and socket are test adapters;
 * installation results and declarations come from the external Runtime. Both phases consume the actual scheduled bytes for the authenticated channel. */
final class ManagedOrderSkill {
    private static final String NODE="skill-test-node";
    private final AgentRuntimeAuthenticationService auth;
    private final SkillManagementMapper managementRows;
    private final ScheduledWorkStore schedules;
    private final SkillInstallRecoveryService delivery;
    private final SkillAgentVersions versions;
    private final SkillPackagePublicationService publisher;
    private final PositionAuthority.Scope scope;
    private final PositionAuthority.Grant grant;
    final SkillMarketplaceService marketplace;
    final SkillManagementService skills;
    final SkillManagementNodePeer.Wire handler;
    private record Channel(SkillManagementNodePeer peer,WebSocketSession session,List<String> frames,
            OrdinaryScopePricing pricing,AgentExternalServicePolicyService.QuoteTarget target) {}
    private final List<Channel> registered=new ArrayList<>();
    ManagedOrderSkill(Path root,SqlSessionTemplate sql,PositionSkillStore positionsStore,PlatformTransactionManager manager,
            FixedTenantAdmissionPolicy partition,
            AgentRuntimeDao rows,AgentRuntimeV1InstallationDao installs,AgentIdentityService identities,HostingRentWorkAdmission hosting,
            SkillTradeService trade,PublishedCapabilityQuoteSpecs specs,SkillAgentVersions versions,AgentRuntimeAuthenticationService auth,
            SkillExecutionSessionRegistry catalog,AgentRuntimeAuthenticationService.Receipt publisherReceipt,
            org.springframework.beans.factory.ObjectProvider<AgentService> agents) throws Exception {
        handler=new SkillManagementNodePeer.Wire(agents);
        this.auth=auth;this.versions=versions;
        managementRows=sql.getMapper(SkillManagementMapper.class);
        var beans=new DefaultListableBeanFactory();
        var market=sql.getMapper(SkillCatalogMapper.class);var app=sql.getMapper(SkillInstallationMapper.class);
        schedules=new ScheduledWorkStore(sql.getMapper(ScheduledWorkMapper.class),partition,manager);
        var commands=new AgentCommandTransportDaoImpl(sql.getMapper(AgentCommandTransportMapper.class));
        beans.registerSingleton("schedules",schedules);
        beans.registerSingleton("writer",new SkillInstallCommandWriter(commands,partition,beans.getBeanProvider(ScheduleService.class),NODE));
        beans.registerSingleton("packages",new SkillPackages(Files.createDirectory(root.resolve("packages"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))));
        beans.registerSingleton("auth",auth);beans.registerSingleton("catalog",catalog);
        beans.registerSingleton("handler",handler);
        beans.registerSingleton("socket",new SkillManagedSessionAdapter(beans.getBeanProvider(AgentWebSocketHandler.class)));
        var packages=beans.getBeanProvider(SkillPackages.class);var channel=beans.getBeanProvider(AgentManagedSessionLookup.class);
        var writer=beans.getBeanProvider(SkillInstallCommandWriter.class);
        var positions=new PositionSkillService(positionsStore,identities,market,manager);
        marketplace=new SkillMarketplaceService(market,app,trade,versions,rows,writer,packages,
                beans.getBeanProvider(AgentRuntimeAuthenticationService.class),channel,manager,positions);
        skills=new SkillManagementService(managementRows,market,app,marketplace,trade,versions,rows,
                installs,auth,identities,packages,writer,channel,beans.getBeanProvider(SkillCapabilityLookup.class),manager,hosting,specs,partition);
        handler.setRuntimeAuthentication(auth);handler.setSkillManagement(skills);handler.setSkillExecutionSessions(catalog);
        var dispatch=new SkillInstallDispatchService(app,market,marketplace,versions,auth,commands,channel,manager);
        dispatch.setManagement(skills);
        delivery=new SkillInstallRecoveryService(sql.getMapper(AgentSkillInstallRecoveryMapper.class),
                new AgentCommandRecoveryDaoImpl(sql.getMapper(AgentCommandRecoveryMapper.class),partition),dispatch,
                manager,partition,beans.getBeanProvider(ScheduleService.class),NODE);
        scope=new PositionAuthority.Scope(publisherReceipt.tenantId(),publisherReceipt.clientId(),publisherReceipt.ownerJiacn());
        grant=new PositionAuthority.Grant("fixture-appointment",1,1,publisherReceipt.agentId(),1,null,true);
        var authority=mock(PositionAuthority.class);
        when(authority.withSkillManagementAuthority(eq(scope),eq(grant),any())).thenAnswer(i->
                new TransactionTemplate(manager).execute(s->((Supplier<?>)i.getArgument(2)).get()));
        publisher=new SkillPackagePublicationService(market,packages,authority,new CapabilityQuotePublication(sql.getMapper(CapabilityQuoteSpecMapper.class)));
    }
    record Published(SkillPackagePublicationService.Publish offer,byte[] archive) {}
    Published publish(CapabilityQuoteSpec spec) throws Exception {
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
        return new Published(offer,archive);
    }
    Provider connect(String socket,AgentRuntimeAuthenticationService.Receipt receipt) {
        return new Provider(socket,receipt);
    }
    @FunctionalInterface interface Check { void run() throws Exception; }
    // Use the same issued native session as the registered channel, not the owner's browser identity.
    record NativeInstall(MockMvc mvc, AgentRuntimeV1SessionResponse session) {
        private org.springframework.mock.web.MockHttpServletResponse send(MockHttpServletRequestBuilder request, String id,
                int status) throws Exception {
            var reply=mvc.perform(request.header("X-Request-Id",id)
                    .header("Authorization",session.scheme()+" "+session.sessionToken())
                    .header("X-Agent-Id",session.canonicalAgentId()).header("X-Agent-Installation-Id",session.installationId())
                    .header("X-Agent-Host-Id",session.hostId()).header("X-Agent-Runtime-Id",session.runtimeInstanceId())
                    .header("X-Agent-Session-Generation",Long.toString(session.sessionGeneration()))).andReturn().getResponse();
            assertEquals(status,reply.getStatus());assertEquals("private, no-store",reply.getHeader("Cache-Control"));
            return reply;
        }
        byte[] download(String path) throws Exception {
            var reply=send(MockMvcRequestBuilders.get(path),UUID.randomUUID().toString(),200);
            assertEquals("application/octet-stream",reply.getContentType());assertEquals("nosniff",reply.getHeader("X-Content-Type-Options"));
            var archive=reply.getContentAsByteArray();assertEquals(Integer.toString(archive.length),reply.getHeader("Content-Length"));
            return archive;
        }
        void expectDenied(String path) throws Exception {
            var reply=send(MockMvcRequestBuilders.get(path),UUID.randomUUID().toString(),403);
            var error=read(reply.getContentAsByteArray(),null);
            assertEquals("SKILL_DOWNLOAD_FORBIDDEN",error.get("code"));assertNull(error.get("data"));
        }
        Map<String,Object> submit(Map<String,Object> result) throws Exception {
            String id=UUID.randomUUID().toString();
            var request=MockMvcRequestBuilders.post("/internal/agent/skill-management/results").contentType("application/json")
                    .content(bytes(map("protocolVersion",1,"requestId",id,"data",result)));
            var envelope=read(send(request,id,200).getContentAsByteArray(),"HttpSuccess");
            assertEquals(id,envelope.get("requestId"));assertEquals("E0",envelope.get("code"));
            var receipt=object(envelope.get("data"));validate("ResultReceipt",receipt);return receipt;
        }
    }

    final class Provider {
        private MeasuredCostProfile installedProfile;
        private final AgentRuntimeAuthenticationService.Receipt receipt;
        private final String socket;
        private final Actor actor;
        private Channel channel;
        private NativeInstall nativeHttp;
        int frameCount() { return channel.frames().size(); }
        void exchangeDiscussion(int start,Map<String,String> expected) throws Exception {
            channel.peer().exchangeDiscussion(handler,channel.session(),channel.frames(),start,expected);
        }
        Map<String,String> replyToDiscussions(java.util.Collection<String> dispatches,boolean formatText) throws Exception {
            return channel.peer().replyToDiscussions(handler,channel.session(),channel.frames(),dispatches,formatText);
        }
        private String lastChange;

        private Provider(String socket,AgentRuntimeAuthenticationService.Receipt receipt) {
            this.socket=socket;this.receipt=receipt;
            actor=new Actor("user-"+receipt.ownerJiacn(),receipt.tenantId(),receipt.clientId(),receipt.ownerJiacn());
        }
        private byte[] next(String phase,String change) {
            int before=frameCount();
            for(var work:schedules.claimDue(NODE,100,60000)) {
                delivery.executeScheduled(new ScheduledInvocation(actor.tenantId(),work.key(),work.claim().revision()));
                assertTrue(schedules.succeed(work));
            }
            assertEquals(before+1,frameCount());
            byte[] wire=channel.frames().get(before).getBytes(StandardCharsets.UTF_8);
            var cmd=object(read(wire,"Command").get("data"));
            assertEquals(change,cmd.get("skillChangeId"));assertEquals(phase,cmd.get("phase"));
            assertEquals(receipt.installationId(),cmd.get("runtimeInstallationId"));assertEquals(receipt.agentId(),cmd.get("agentId"));
            return wire;
        }
        private SkillCapabilityLookup.Catalog declaration(List<Map<String,Object>> frames) {
            var reports=frames.stream().filter(row->"catalog".equals(row.get("kind"))).toList();
            assertEquals(1,reports.size());var report=object(reports.getFirst().get("value"));
            assertEquals(receipt.agentId(),report.get("agentId"));assertEquals(receipt.installationId(),report.get("runtimeInstallationId"));
            assertEquals(receipt.runtimeInstanceId(),report.get("runtimeInstanceId"));
            assertEquals(Long.toString(receipt.sessionGeneration()),report.get("sessionGeneration"));
            return SkillManagementNodePeer.catalog(report);
        }
        private String commandState(String id) {
            return managementRows.findCommand(actor.tenantId(),actor.clientId(),id).getState();
        }
        private void acknowledge(byte[] raw) throws Exception {
            var ack=read(raw,"CommandAck");String id=text(object(ack.get("data")),"commandId");
            assertEquals("PENDING",commandState(id));
            for(var other:registered) {
                if(other==channel)continue;
                int start=other.frames().size();
                handler.handleMessage(other.session(),new TextMessage(raw));
                assertEquals(start+1,other.frames().size());
                var error=read(other.frames().get(start).getBytes(StandardCharsets.UTF_8),null);
                assertEquals("SKILL_DELIVERY_FENCED",error.get("code"));assertEquals(ack.get("messageId"),error.get("correlationId"));
                assertEquals("PENDING",commandState(id));
                System.out.println("MANAGED_ACK_DENIED other=1 pending=1");
            }
            int before=frameCount();
            for(int attempt=0;attempt<2;attempt++) {
                handler.handleMessage(channel.session(),new TextMessage(raw));
                assertEquals(before,frameCount());assertEquals("RECEIVED",commandState(id));
            }
            System.out.println("MANAGED_ACK received=1 replay=1");
        }
        private SkillCapabilityLookup.Catalog deliver(byte[] wire,String outcome) throws Exception {
            var peer=channel.peer();var rows=peer.receive(wire);
            assertEquals(List.of("ack","result","catalog","done"),rows.stream().map(row->text(row,"kind")).toList());
            acknowledge(Base64.getDecoder().decode(text(rows.getFirst(),"wireBase64")));
            var result=read(Base64.getDecoder().decode(text(rows.get(1),"wireBase64")),"Result");
            var evidence=object(object(result.get("data")).get("evidence"));
            assertEquals(outcome,evidence.get("outcome"),()->"Runtime reason: "+evidence.get("reasonCode"));
            var accepted=nativeHttp.submit(result);assertEquals(accepted,nativeHttp.submit(result));
            assertEquals(result.get("messageId"),accepted.get("correlationId"));
            assertEquals("ACCEPTED",object(accepted.get("data")).get("receiptStatus"));
            var observed=declaration(rows);
            assertTrue(observed.sameExecutionFacts(declaration(peer.receive(bytes(accepted)))));
            return observed;
        }
        Actor registerEmpty(SkillManagementNodePeer peer,Path root,OrdinaryScopePricing pricing,long binding) throws Exception {
            var initial=peer.call(map("op","init","root",root.resolve("runtime").toAbsolutePath().toString(),
                    "apiOrigin","http://127.0.0.1","profileId",receipt.agentId(),
                    "scope",map("tenantId",actor.tenantId(),"clientId",actor.clientId(),"ownerJiacn",actor.ownerJiacn(),"agentId",receipt.agentId()),
                    "fence",map("installationId",receipt.installationId(),"hostId",receipt.hostId(),"runtimeInstanceId",receipt.runtimeInstanceId(),
                            "sessionGeneration",Long.toString(receipt.sessionGeneration())),"packages",List.of()));
            assertEquals("NO_EXECUTABLE_RUNNERS",initial.getFirst().get("dependencyBoundary"));
            var empty=declaration(initial);assertTrue(empty.skills().isEmpty());
            String agent=receipt.agentId();var proof=auth.currentRegisteredProof(actor.tenantId(),actor.clientId(),agent);
            var fence=new SessionFence(receipt.installationId(),receipt.hostId(),receipt.runtimeInstanceId(),receipt.sessionGeneration());
            var frames=new java.util.concurrent.CopyOnWriteArrayList<String>();var session=SkillManagementNodePeer.socket(socket,proof,frames);
            var subject=new AgentExternalServicePolicyService.QuoteTarget(agent,actor.ownerJiacn(),binding,0);
            handler.setPricingProfiles(pricing.profiles);handler.afterConnectionEstablished(session);
            assertFalse(handler.isManagedSkillSessionReady(actor.tenantId(),actor.clientId(),agent,fence));
            peer.registerEmpty(handler,session,frames,pricing.profiles,subject);
            assertTrue(handler.isManagedSkillSessionReady(actor.tenantId(),actor.clientId(),agent,fence));
            channel=new Channel(peer,session,frames,pricing,subject);registered.add(channel);
            System.out.println("MANAGED_REGISTER before=0 after=1 profiles=0");
            return actor;
        }
        MeasuredCostProfile activate(Published product,String id,NativeInstall http) throws Exception {
            nativeHttp=http;
            var offer=product.offer();
            CapabilityQuoteSpec spec=channel.pricing().spec;
            String agent=receipt.agentId();
            var prepare=next("PREPARE",id);
            var command=object(read(prepare,"Command").get("data"));var target=object(command.get("target"));
            String installation=text(target,"skillInstallationId"),path=text(command,"downloadPath");
            assertEquals("/internal/agent/skill-installations/"+installation+"/package",path);
            byte[] downloaded=nativeHttp.download(path);assertArrayEquals(product.archive(),downloaded);
            String digest=offer.packageSha256();assertEquals(digest,target.get("packageSha256"));assertEquals(offer.productVersionId(),target.get("productVersionId"));
            channel.peer().call(map("op","putPackage","skillInstallationId",installation,"base64",Base64.getEncoder().encodeToString(downloaded)));
            assertTrue(deliver(prepare,"PREPARED").skills().isEmpty());
            var live=deliver(next("ACTIVATE",id),"APPLIED");
            nativeHttp.expectDenied(path); // The original PREPARE package grant has expired.
            System.out.println("NATIVE_INSTALL download=1 results=2 replay=2 expiredDenied=1");
            assertTrue(skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).isEmpty());
            assertEquals(1,live.skills().size());var fact=live.skills().getFirst();
            assertEquals(installation,fact.skillInstallationId());assertEquals(digest,fact.packageSha256());
            assertEquals(offer.productVersionId(),fact.productVersionId());assertTrue(fact.enabled());
            assertEquals("VERIFYING",skills.change(actor,agent,id).get("status"));
            var measured=channel.peer().refreshCosts(handler,channel.session(),channel.frames(),channel.pricing().profiles,
                    channel.target(),()->assertEquals("SUCCEEDED",skills.change(actor,agent,id).get("status")),1,true).profiles().getFirst();
            assertEquals(List.of(new MeasuredCostProfile.Slot(0,spec.capabilityId(),spec.version(),spec.specSha(),List.of(),
                    fact.skillKey(),fact.skillVersion(),digest,installation)),measured.scopePattern());
            assertEquals("NATIVE_LOCAL_ARTIFACT_TEXT_V1",measured.capturePolicyVersion());
            var capability=new SkillManagementService.QuoteCapability(spec.capabilityId(),spec.version(),spec.specSha(),
                    fact.skillKey(),fact.skillVersion(),digest,installation);
            assertEquals(Set.of(capability),skills.quoteCapabilities(new SkillCapabilityLookup.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn(),agent),
                    receipt.installationId(),receipt.hostId()));
            installedProfile=measured;
            lastChange=id;
            return measured;
        }
        // Keep the same installation, session, command scheduler and measurement sequence throughout.
        Map<String,Object> requestPolicy(boolean enabled) {
            String agent=receipt.agentId(),action=enabled?"ENABLE":"DISABLE";
            var prior=skills.change(actor,agent,lastChange);
            String installed=text(object(prior.get("target")),"skillInstallationId");
            var data=map("action",action,"skillKey",prior.get("skillKey"),"sourceSkillInstallationId",installed,
                    "expectedAgentVersion",Long.toString(versions.readOwned(actor,agent)),"expectedSkillRevision",prior.get("skillRevision"));
            var change=skills.create(actor,agent,"policy-"+action,"policy-request-"+action,data,false);
            assertEquals(installed,object(change.get("target")).get("skillInstallationId"));
            return change;
        }
        void setEnabled(boolean enabled,Check beforeDelivery) throws Exception {
            String agent=receipt.agentId();
            var change=requestPolicy(enabled);
            String installed=text(object(change.get("target")),"skillInstallationId");
            String id=text(change,"skillChangeId");
            assertTrue(skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).isEmpty());
            beforeDelivery.run();
            var reported=deliver(next("POLICY",id),"APPLIED");
            assertEquals(1,reported.skills().size());var fact=reported.skills().getFirst();
            assertEquals(installed,fact.skillInstallationId());assertEquals(enabled,fact.enabled());
            var report=channel.peer().refreshCosts(handler,channel.session(),channel.frames(),channel.pricing().profiles,
                    channel.target(),()->{
                        var current=skills.change(actor,agent,id);
                        assertEquals("SUCCEEDED",current.get("status"));assertEquals(true,current.get("runtimeSynced"));
                        assertEquals(enabled,current.get("desiredEnabled"));
                        assertEquals(installed,object(current.get("target")).get("skillInstallationId"));
                    },3,enabled);
            if(enabled) assertEquals(installedProfile.scopePattern(),report.profiles().getFirst().scopePattern());
            assertEquals(enabled?1:0,skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).size());
            lastChange=id;
        }
    }
}
