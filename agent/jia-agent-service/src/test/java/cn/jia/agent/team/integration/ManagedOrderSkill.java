package cn.jia.agent.team.integration;

import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.AgentRuntimeV1InstallationDao;
import cn.jia.agent.dao.impl.AgentCommandRecoveryDaoImpl;
import cn.jia.agent.dao.impl.AgentCommandTransportDaoImpl;
import cn.jia.agent.entity.AgentRawCommandDispatchResult;
import cn.jia.agent.entity.AgentRuntimeV1SessionResponse;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.hosting.HostingRentWorkAdmission;
import cn.jia.agent.mapper.*;
import cn.jia.agent.mapper.skill.*;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.agent.position.PositionSkillStore;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.service.*;
import cn.jia.agent.skill.*;
import cn.jia.agent.skill.quote.CapabilityQuoteSpec;
import cn.jia.agent.skill.quote.MeasuredCostProfile;
import cn.jia.chat.handler.SkillExecutionSessionRegistry;
import cn.jia.chat.handler.SkillManagementNodePeer;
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
final class ManagedOrderSkill implements AgentManagedSessionLookup {
    private static final String NODE="skill-test-node";
    private final AgentRuntimeAuthenticationService auth;
    private final SkillExecutionSessionRegistry catalog;
    private final ScheduledWorkStore schedules;
    private final SkillInstallRecoveryService delivery;
    private final SkillAgentVersions versions;
    private final SkillPackagePublicationService publisher;
    private final PositionAuthority.Scope scope;
    private final PositionAuthority.Grant grant;
    final SkillMarketplaceService marketplace;
    final SkillManagementService skills;
    final SkillManagementNodePeer.Wire handler;
    private final Map<String,Provider> providers=new HashMap<>();
    private record Channel(SkillManagementNodePeer peer,SkillManagementNodePeer.Wire handler,
            org.springframework.web.socket.WebSocketSession session,List<String> frames,OrdinaryScopePricing pricing,
            AgentExternalServicePolicyService.QuoteTarget target,MeasuredCostProfile installed) {}
    ManagedOrderSkill(Path root,SqlSessionTemplate sql,PositionSkillStore positionsStore,PlatformTransactionManager manager,
            FixedTenantAdmissionPolicy partition,
            AgentRuntimeDao rows,AgentRuntimeV1InstallationDao installs,AgentIdentityService identities,HostingRentWorkAdmission hosting,
            SkillTradeService trade,PublishedCapabilityQuoteSpecs specs,SkillAgentVersions versions,AgentRuntimeAuthenticationService auth,
            SkillExecutionSessionRegistry catalog,AgentRuntimeAuthenticationService.Receipt publisherReceipt,
            org.springframework.beans.factory.ObjectProvider<AgentService> agents) throws Exception {
        handler=new SkillManagementNodePeer.Wire(agents);
        this.auth=auth;this.catalog=catalog;this.versions=versions;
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
        var positions=new PositionSkillService(positionsStore,identities,market,manager);
        marketplace=new SkillMarketplaceService(market,app,trade,versions,rows,writer,packages,
                beans.getBeanProvider(AgentRuntimeAuthenticationService.class),channel,manager,positions);
        skills=new SkillManagementService(sql.getMapper(SkillManagementMapper.class),market,app,marketplace,trade,versions,rows,
                installs,auth,identities,packages,writer,channel,beans.getBeanProvider(SkillCapabilityLookup.class),manager,hosting,specs,partition);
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
    @Override public boolean isReady(String tenant,String client,String agent,SessionFence fence) {
        var provider=providers.get(agent);
        return provider!=null && provider.ready(tenant,client,agent,fence);
    }
    @Override public AgentRawCommandDispatchResult dispatch(String tenant,String client,String agent,SessionFence fence,byte[] wire) {
        assertTrue(isReady(tenant,client,agent,fence));providers.get(agent).sent.add(wire);return AgentRawCommandDispatchResult.sent(1,1);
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
        var provider=new Provider(socket,receipt);
        assertNull(providers.putIfAbsent(receipt.agentId(),provider));
        return provider;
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
        private final Queue<byte[]> sent=new ArrayDeque<>();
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
        private boolean ready(String tenant,String client,String agent,SessionFence fence) {
            return receipt.agentId().equals(agent)&&receipt.tenantId().equals(tenant)&&receipt.clientId().equals(client)
                    &&new SessionFence(receipt.installationId(),receipt.hostId(),receipt.runtimeInstanceId(),receipt.sessionGeneration()).equals(fence)
                    &&auth.isCurrentBinding(socket,tenant,client,actor.ownerJiacn(),agent,receipt.runtimeInstanceId());
        }
        private byte[] next(String phase,String change) {
            for(var work:schedules.claimDue(NODE,100,60000)) {
                delivery.executeScheduled(new ScheduledInvocation(actor.tenantId(),work.key(),work.claim().revision()));
                assertTrue(schedules.succeed(work));
            }
            assertEquals(1,sent.size());byte[] wire=sent.remove();var cmd=object(read(wire,"Command").get("data"));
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
        private SkillCapabilityLookup.Catalog deliver(SkillManagementNodePeer peer,byte[] wire,String outcome,
                AgentRuntimeAuthenticationService.Proof proof) throws Exception {
            var rows=peer.receive(wire);
            assertEquals(List.of("ack","result","catalog","done"),rows.stream().map(row->text(row,"kind")).toList());
            var ack=read(Base64.getDecoder().decode(text(rows.getFirst(),"wireBase64")),"CommandAck");
            skills.acknowledge(proof,ack);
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
        Actor registerEmpty(SkillManagementNodePeer peer,Path root) throws Exception {
            var initial=peer.call(map("op","init","root",root.resolve("runtime").toAbsolutePath().toString(),
                    "apiOrigin","http://127.0.0.1","profileId",receipt.agentId(),
                    "scope",map("tenantId",actor.tenantId(),"clientId",actor.clientId(),"ownerJiacn",actor.ownerJiacn(),"agentId",receipt.agentId()),
                    "fence",map("installationId",receipt.installationId(),"hostId",receipt.hostId(),"runtimeInstanceId",receipt.runtimeInstanceId(),
                            "sessionGeneration",Long.toString(receipt.sessionGeneration())),"packages",List.of()));
            assertEquals("NO_EXECUTABLE_RUNNERS",initial.getFirst().get("dependencyBoundary"));
            var empty=declaration(initial);assertTrue(empty.skills().isEmpty());
            InstalledPurposeHttpFixture.register(catalog,auth,socket,receipt,empty);
            return actor;
        }
        MeasuredCostProfile activate(Published product,OrdinaryScopePricing pricing,SkillManagementNodePeer peer,
                String id,long binding,NativeInstall http) throws Exception {
            nativeHttp=http;
            var offer=product.offer();
            CapabilityQuoteSpec spec=pricing.spec;
            String agent=receipt.agentId();var proof=auth.currentRegisteredProof(actor.tenantId(),actor.clientId(),agent);
            var prepare=next("PREPARE",id);
            var command=object(read(prepare,"Command").get("data"));var target=object(command.get("target"));
            String installation=text(target,"skillInstallationId"),path=text(command,"downloadPath");
            assertEquals("/internal/agent/skill-installations/"+installation+"/package",path);
            byte[] downloaded=nativeHttp.download(path);assertArrayEquals(product.archive(),downloaded);
            String digest=offer.packageSha256();assertEquals(digest,target.get("packageSha256"));assertEquals(offer.productVersionId(),target.get("productVersionId"));
            peer.call(map("op","putPackage","skillInstallationId",installation,"base64",Base64.getEncoder().encodeToString(downloaded)));
            assertTrue(deliver(peer,prepare,"PREPARED",proof).skills().isEmpty());
            var live=deliver(peer,next("ACTIVATE",id),"APPLIED",proof);
            nativeHttp.expectDenied(path); // The original PREPARE package grant has expired.
            System.out.println("NATIVE_INSTALL download=1 results=2 replay=2 expiredDenied=1");
            assertTrue(skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).isEmpty());
            assertEquals(1,live.skills().size());var fact=live.skills().getFirst();
            assertEquals(installation,fact.skillInstallationId());assertEquals(digest,fact.packageSha256());
            assertEquals(offer.productVersionId(),fact.productVersionId());assertTrue(fact.enabled());
            assertEquals("VERIFYING",skills.change(actor,agent,id).get("status"));
            handler.setRuntimeAuthentication(auth);handler.setSkillManagement(skills);
            handler.setSkillExecutionSessions(catalog);handler.setPricingProfiles(pricing.profiles);
            var frames=new java.util.concurrent.CopyOnWriteArrayList<String>();var session=SkillManagementNodePeer.socket(socket,proof,frames);
            handler.afterConnectionEstablished(session);
            var subject=new AgentExternalServicePolicyService.QuoteTarget(agent,actor.ownerJiacn(),binding,0);
            var measured=peer.registerCosts(handler,session,frames,pricing.profiles,subject,
                    ()->assertEquals("SUCCEEDED",skills.change(actor,agent,id).get("status")));
            assertEquals(List.of(new MeasuredCostProfile.Slot(0,spec.capabilityId(),spec.version(),spec.specSha(),List.of(),
                    fact.skillKey(),fact.skillVersion(),digest,installation)),measured.scopePattern());
            assertEquals("NATIVE_LOCAL_ARTIFACT_TEXT_V1",measured.capturePolicyVersion());
            var capability=new SkillManagementService.QuoteCapability(spec.capabilityId(),spec.version(),spec.specSha(),
                    fact.skillKey(),fact.skillVersion(),digest,installation);
            assertEquals(Set.of(capability),skills.quoteCapabilities(new SkillCapabilityLookup.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn(),agent),
                    receipt.installationId(),receipt.hostId()));
            channel=new Channel(peer,handler,session,frames,pricing,subject,measured);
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
            var proof=auth.currentRegisteredProof(actor.tenantId(),actor.clientId(),agent);
            var reported=deliver(channel.peer(),next("POLICY",id),"APPLIED",proof);
            assertEquals(1,reported.skills().size());var fact=reported.skills().getFirst();
            assertEquals(installed,fact.skillInstallationId());assertEquals(enabled,fact.enabled());
            var report=channel.peer().refreshCosts(channel.handler(),channel.session(),channel.frames(),channel.pricing().profiles,
                    channel.target(),()->{
                        var current=skills.change(actor,agent,id);
                        assertEquals("SUCCEEDED",current.get("status"));assertEquals(true,current.get("runtimeSynced"));
                        assertEquals(enabled,current.get("desiredEnabled"));
                        assertEquals(installed,object(current.get("target")).get("skillInstallationId"));
                    },3,enabled);
            if(enabled) assertEquals(channel.installed().scopePattern(),report.profiles().getFirst().scopePattern());
            assertEquals(enabled?1:0,skills.citableSkillPurposes(actor.tenantId(),actor.clientId(),agent).size());
            lastChange=id;
        }
    }
}
