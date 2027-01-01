package cn.jia.chat.handler;

import cn.jia.agent.entity.AgentRawCommandDispatchResult;
import cn.jia.agent.security.CostProfileReportJson;
import cn.jia.agent.security.RegisteredPricingProfiles;
import cn.jia.agent.service.AgentExternalServicePolicyService;
import cn.jia.agent.skill.quote.MeasuredCostProfile;
import cn.jia.agent.service.SkillCapabilityLookup;
import cn.jia.agent.service.impl.AgentCommandCanonicalCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static cn.jia.agent.skill.SkillManagementCodec.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real HTTP adapter -> MySQL/outbox -> Node manager/registry -> actual Java WS consumer.
 * Servlet/socket/authenticated identity remain explicit adapters. No browser, model or paid IO.
 * These tests use ordinary instruction packages; no executable runner readiness is fabricated. */
public class SkillManagementNodeMySqlTest extends SkillManagementWireMySqlTest {
    @TempDir Path nodeScratch;

    private boolean pdfFirstInstall;
    @Override protected Map<String,Object> quoteData() {
        if(!pdfFirstInstall)return super.quoteData();
        return map("action","INSTALL","agentId",AGENT,"skillKey","pdf-export","sourceSkillInstallationId",null,"targetProductVersionId","spv_pdf_1",
            "expectedAgentVersion",Long.toString(versions.readOwned(ACTOR,AGENT)),"expectedSkillRevision","0","approvedPermissions",List.of());
    }
    private final class NodeSession implements AutoCloseable {
        final SkillManagementNodePeer peer;
        final Wire handler;
        final WebSocketSession socket;
        final List<String> frames=new ArrayList<>();
        final Set<String> dispatched=new LinkedHashSet<>();
        int results,receipts;
        final RegisteredPricingProfiles costs;
        NodeSession(boolean executableProbes) throws Exception {this(executableProbes,null);}
        NodeSession(boolean executableProbes,RegisteredPricingProfiles costs) throws Exception {
            this.costs=costs;
            peer=new SkillManagementNodePeer(nodeScratch);handler=wire();var registry=new SkillExecutionSessionRegistry();handler.setSkillExecutionSessions(registry);
            when(capabilities.lookup(any(),any())).thenAnswer(call->registry.lookup(call.getArgument(0),call.getArgument(1)));
            socket=socket(frames);
            try {
            if(costs!=null)handler.setPricingProfiles(costs);
            register(handler,socket,null,frames);
            var initialized=peer.call(map("op","init","root",nodeScratch.resolve("runtime").toAbsolutePath().toString(),
                "apiOrigin","http://127.0.0.1","profileId","java-owned-mysql-runtime",
                "scope",map("tenantId",ACTOR.tenantId(),"clientId",ACTOR.clientId(),"ownerJiacn",ACTOR.ownerJiacn(),"agentId",AGENT),
                "fence",map("installationId",runtime.getRuntimeInstallationId(),"hostId","host-1","runtimeInstanceId","runtime-1","sessionGeneration","1"),
                "packages",List.of(),"testExecutableReadiness",executableProbes));
            assertEquals(executableProbes?"TEST_PROBES_NO_EXECUTION":"NO_EXECUTABLE_RUNNERS",initialized.getFirst().get("dependencyBoundary"));
            consume(initialized);
            when(sessions.dispatch(anyString(),anyString(),anyString(),any(),any())).thenAnswer(call->{
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),"Node transport IO must be after commit");
                byte[] original=call.getArgument(4);var envelope=read(original,"Command");String command=text(object(envelope.get("data")),"commandId");
                assertArrayEquals(original,jdbc.queryForObject("SELECT wire_payload FROM agent_outbox_event WHERE command_id=?",byte[].class,command));
                assertArrayEquals(AgentCommandCanonicalCodec.sha256(original),jdbc.queryForObject("SELECT wire_payload_hash FROM agent_outbox_event WHERE command_id=?",byte[].class,command));
                dispatched.add(command);consume(peer.receive(original));return AgentRawCommandDispatchResult.sent(1,1);
            });
            } catch(Exception|AssertionError failure) {
                try {peer.close();} catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;
            }
        }
        void consume(List<Map<String,Object>> rows) throws Exception {
            var committed=new ArrayList<byte[]>();
            for(var row:rows) {
                String kind=text(row,"kind");
                if(Set.of("ack","result").contains(kind)) {
                    byte[] original=Base64.getDecoder().decode(text(row,"wireBase64"));int before=frames.size();
                    handler.raw(socket,new String(original,StandardCharsets.UTF_8));
                    if("result".equals(kind)) {
                        results++;assertEquals(before+1,frames.size(),()->"Actual result must yield one post-commit receipt; result="+new String(original,StandardCharsets.UTF_8)+" replies="+frames.subList(before,frames.size()));
                        byte[] receipt=frames.getLast().getBytes(StandardCharsets.UTF_8);var accepted=read(receipt,null);
                        assertEquals("E0",accepted.get("code"),()->"Result rejected; result="+new String(original,StandardCharsets.UTF_8)+" reply="+new String(receipt,StandardCharsets.UTF_8));
                        validate("ResultReceipt",accepted);assertEquals("ACCEPTED",object(accepted.get("data")).get("receiptStatus"));
                        var event=read(original,"Result");assertEquals(event.get("messageId"),accepted.get("correlationId"));
                        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM agent_skill_management_result WHERE message_id=?",Integer.class,event.get("messageId")));
                        committed.add(receipt);receipts++;
                    } else {
                        assertEquals(before,frames.size(),()->"Valid ACK must not produce an error reply; ack="+new String(original,StandardCharsets.UTF_8)+" replies="+frames.subList(before,frames.size()));
                        read(original,"CommandAck"); // also validate the exact, unmodified peer bytes
                    }
                } else if("catalog".equals(kind)) {
                    var adapter=object(row.get("value"));validate("CapabilityAdapterInput",adapter);
                    assertEquals(AGENT,adapter.get("agentId"));assertEquals(runtime.getRuntimeInstallationId(),adapter.get("runtimeInstallationId"));
                    // The cost case must not pre-confirm a new catalog through the Java fixture.
                    if(costs==null)register(handler,socket,adapter.get("skillExecution"),frames);
                }
            }
            // Feed the actual durable Java receipts back to the real Runtime journal.
            for(byte[] receipt:committed)consume(peer.receive(receipt));
        }
        List<Map<String,Object>> exchangeRegistration(List<Map<String,Object>> rows,int expectedProfiles) throws Exception {
            assertEquals(List.of("registration","done"),rows.stream().map(row->text(row,"kind")).toList());
            byte[] raw=Base64.getDecoder().decode(text(rows.getFirst(),"wireBase64"));
            var request=read(raw,null);assertEquals("agent.register",request.get("messageType"));
            var report=CostProfileReportJson.readWire(object(request.get("data")).get("pricingProfiles"));
            assertEquals(expectedProfiles,report.profiles().size());
            int before=frames.size();handler.raw(socket,new String(raw,StandardCharsets.UTF_8));
            var replies=frames.subList(before,frames.size()).stream().filter(frame->
                    "agent.registered".equals(read(frame.getBytes(StandardCharsets.UTF_8),null).get("messageType"))).toList();
            assertEquals(1,replies.size());byte[] ack=replies.getFirst().getBytes(StandardCharsets.UTF_8);
            assertEquals(request.get("messageId"),read(ack,null).get("correlationId"));
            var target=new AgentExternalServicePolicyService.QuoteTarget(AGENT,ACTOR.ownerJiacn(),7,0);
            var observed=costs.read(ACTOR.tenantId(),ACTOR.clientId(),List.of(target),false).get(AGENT);
            assertNotNull(observed,"registered report must be readable before the next frame");
            assertEquals(report,CostProfileReportJson.read(observed.canonical()));
            return peer.call(map("op","registrationAck","wireBase64",Base64.getEncoder().encodeToString(ack)));
        }
        void supply(Map<String,Object> change) throws Exception {
            String installation=text(object(change.get("target")),"skillInstallationId");
            var body=new java.io.ByteArrayOutputStream(); service.writePackage(proof(),installation,length->body); // real authenticated package service
            peer.call(map("op","putPackage","skillInstallationId",installation,"base64",Base64.getEncoder().encodeToString(body.toByteArray())));
        }
        Map<String,Object> complete(Map<String,Object> change,boolean packageRequired) throws Exception {
            if(packageRequired)supply(change);
            // Bounded phase count, not a wait/retry loop. PREPARE creates ACTIVATE transactionally.
            runSkillSchedules();if(Set.of("INSTALL","UPGRADE").contains(change.get("action")))runSkillSchedules();
            var completed=current(change);assertEquals("SUCCEEDED",completed.get("status"),()->json(completed));assertEquals(true,completed.get("runtimeSynced"));return completed;
        }
        @Override public void close() throws Exception {try{handler.afterConnectionClosed(socket,CloseStatus.NORMAL);}finally{peer.close();}}
    }
    @org.junit.jupiter.api.Tag("fixed-partition") @Test void installedCatalogBeforeCostsOnActualRuntimeWire() throws Exception {
        var costs=persistentCosts();publishPricedInstruction();
        try(var node=new NodeSession(false,costs)) {
            var request=quoteData();request.put("skillKey","pdf-export");request.put("targetProductVersionId","spv_pdf_2");
            var change=installOverHttp(request);var target=object(change.get("target"));
            node.supply(change);runSkillSchedules();runSkillSchedules();
            assertEquals(2,node.receipts);assertEquals("VERIFYING",current(change).get("status"));
            var catalog=node.peer.call(map("op","registerCosts"));
            var measured=node.exchangeRegistration(catalog,0);
            assertEquals("SUCCEEDED",current(change).get("status"));
            assertExternalPurpose(text(target,"skillInstallationId"),"2.0.0");
            var done=node.exchangeRegistration(measured,1);
            assertEquals(List.of("done"),done.stream().map(row->text(row,"kind")).toList());
            var spec=exportSpec();var stored=CostProfileReportJson.read(jdbc.queryForObject(
                    "SELECT pricing_profiles_json FROM agent_runtime WHERE agent_id=?",String.class,AGENT));
            assertEquals(2,stored.sequence());var profile=stored.profiles().getFirst();
            assertEquals(List.of(new MeasuredCostProfile.Slot(0,spec.capabilityId(),spec.version(),spec.specSha(),List.of(),
                    "pdf-export","2.0.0",text(target,"packageSha256"),text(target,"skillInstallationId"))),profile.scopePattern());
            assertEquals("NATIVE_LOCAL_ARTIFACT_TEXT_V1",profile.capturePolicyVersion());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM economy_skill_order",Integer.class));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        }
    }
    @Test void firstInstallWithRealNodePeer() throws Exception {
        try(var node=new NodeSession(false)) {
            var accepted=installOverHttp();assertEquals("INSTALL",accepted.get("action"));var completed=node.complete(accepted,true);
            assertEquals("CAPTURED",completed.get("fundingStatus"));assertEquals(2,node.results);assertEquals(2,node.receipts);assertEquals(2,node.dispatched.size());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM economy_skill_order",Integer.class));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM agent_outbox_event",Integer.class));
            var replay=node.peer.call(map("op","replay"));assertTrue(replay.stream().noneMatch(r->"result".equals(r.get("kind"))),"Committed receipts must retire real Node result outbox");
            node.consume(replay);
        }
    }
    @Test void realNativeNodeUpgradeAndPolicyKeepOldTaskPinnedWithoutBorrowingCurrent() throws Exception {
        pdfFirstInstall=true;publishInstruction("1.0.0",1);
        try(var node=new NodeSession(false)) {
            var first=node.complete(installOverHttp(),true);String old=text(object(first.get("target")),"skillInstallationId");
            var binding=service.admitNative(scope(),"pdf-export",old,()->service.executionBinding("0",ACTOR.clientId(),"old-execution","a".repeat(64),1,AGENT,old));
            publishInstruction("2.0.0",2);
            jdbc.update("INSERT INTO agent_skill_upgrade_policy VALUES (?,?,?,?,?)","0",ACTOR.clientId(),"spv_pdf_1","spv_pdf_2","COVERED");
            var upgrade=packageChange("UPGRADE",old,text(first,"skillRevision"),"spv_pdf_2");node.supply(upgrade);
            assertThrows(cn.jia.agent.skill.SkillMarketplaceException.class,()->service.admitNative(scope(),"pdf-export",old,()->"never"));
            runSkillSchedules();assertEquals("ACTIVATING",current(upgrade).get("status"));
            assertThrows(cn.jia.agent.skill.SkillMarketplaceException.class,()->service.admitNative(scope(),"pdf-export",old,()->"never"));
            runSkillSchedules();upgrade=current(upgrade);assertEquals("SUCCEEDED",upgrade.get("status"));
            assertNotEquals(old,object(upgrade.get("target")).get("skillInstallationId"));
            assertEquals(binding,service.executionBinding("0",ACTOR.clientId(),"old-execution","a".repeat(64),1,AGENT,old));
            // COVERED permits the upgrade; it does not waive the separate operation fee.
            assertEquals("CAPTURED",first.get("fundingStatus"));assertEquals("CAPTURED",upgrade.get("fundingStatus"));
            String settled="""
                    SELECT o.order_id,o.product_version_id,o.price_wen,o.capture_transaction_id,e.captured_wen
                    FROM economy_skill_order o JOIN economy_escrow e
                    ON e.tenant_id=o.tenant_id AND e.client_id=o.client_id AND e.escrow_id=o.escrow_id AND e.business_id=o.order_id
                    WHERE e.business_type='SKILL_ORDER' AND e.refunded_wen=0 AND o.capture_transaction_id IS NOT NULL
                    ORDER BY o.product_version_id
                    """;
            var payments=jdbc.queryForList(settled);
            assertEquals(List.of(first.get("orderId"),upgrade.get("orderId")),payments.stream().map(r->r.get("order_id")).toList());
            for(String field:List.of("price_wen","captured_wen"))
                assertEquals(List.of(50L,20L),payments.stream().map(r->r.get(field)).toList());
            assertEquals(99_999_930L,jdbc.queryForObject("SELECT balance_wen FROM economy_account WHERE account_id='wallet'",Long.class));
            var disabled=policyChange("DISABLE",upgrade);String active=text(object(upgrade.get("target")),"skillInstallationId");
            assertThrows(cn.jia.agent.skill.SkillMarketplaceException.class,()->service.admitNative(scope(),"pdf-export",active,()->"never"));
            disabled=node.complete(disabled,false);assertEquals(false,disabled.get("desiredEnabled"));
            var resolved=node.peer.call(map("op","resolveNativeTask","executionBinding",binding));
            var exact=object(resolved.stream().filter(r->"taskPackage".equals(r.get("kind"))).findFirst().orElseThrow().get("value"));
            for(String field:List.of("skillInstallationId","productVersionId","skillKey","skillVersion","packageSha256","manifestSha256","approvedPermissionsSha256"))
                assertEquals(binding.get(field),exact.get(field),field);
            var enabled=node.complete(policyChange("ENABLE",disabled),false);
            assertEquals(active,object(enabled.get("target")).get("skillInstallationId"));
            assertEquals("new-admission",service.admitNative(scope(),"pdf-export",active,()->"new-admission"));
            assertEquals(payments,jdbc.queryForList(settled),"Policy commands must not replace either captured payment");
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM economy_skill_order",Integer.class));
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
            assertEquals(99_999_930L,jdbc.queryForObject("SELECT balance_wen FROM economy_account WHERE account_id='wallet'",Long.class));
            assertEquals(6,node.dispatched.size());assertEquals(6,node.results);assertEquals(node.results,node.receipts);
        }
    }

}
