package cn.jia.chat.handler;

import cn.jia.chat.config.AgentRuntimeHandshakeInterceptor;
import cn.jia.chat.dao.ChatMessageDao;
import cn.jia.chat.service.ChatConversationEventBroker;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.socket.*;
import cn.jia.agent.common.AgentMessageWire;
import cn.jia.agent.security.*;
import cn.jia.agent.service.*;
import cn.jia.agent.skill.quote.CostProfileReport;
import cn.jia.agent.skill.quote.MeasuredCostProfile;
import static org.mockito.Mockito.*;
import cn.jia.agent.service.impl.AgentCommandCanonicalCodec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static cn.jia.agent.skill.SkillManagementCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/** Shared test transport to the pinned external Runtime manager and registry; never a fallback executor. */
public final class SkillManagementNodePeer implements AutoCloseable {
    public static final class Wire extends AgentWebSocketHandler {
        public Wire(ObjectProvider<AgentService> agents){super(mock(ChatClient.class),agents,mock(ChatMessageDao.class),mock(ChatConversationEventBroker.class));}
        void accept(WebSocketSession session,Map<String,Object> value){handleTextMessage(session,new TextMessage(json(value)));}
        void raw(WebSocketSession session,String value){handleTextMessage(session,new TextMessage(value));}
    }
    public static WebSocketSession socket(String id,AgentRuntimeAuthenticationService.Proof proof,List<String> frames) throws Exception {
        var session=mock(WebSocketSession.class);when(session.getId()).thenReturn(id);when(session.isOpen()).thenReturn(true);
        var scope=proof.scope();Map<String,Object> attrs=new HashMap<>();
        attrs.put("agentId",scope.agentId());attrs.put("jiacn",scope.ownerJiacn());attrs.put("clientId",scope.clientId());
        attrs.put("tenantId",scope.tenantId());attrs.put("runtimeInstanceId",scope.runtimeInstanceId());
        attrs.put(AgentRuntimeHandshakeInterceptor.PROOF_ATTRIBUTE,proof);when(session.getAttributes()).thenReturn(attrs);
        when(session.getHandshakeHeaders()).thenReturn(new org.springframework.http.HttpHeaders());
        doAnswer(call->{frames.add(((TextMessage)call.getArgument(0)).getPayload());return null;}).when(session).sendMessage(any());
        return session;
    }
    // The external peer owns both frames. Verify what the scoped quote reader sees before forwarding each ACK.
    public void registerEmpty(Wire handler,WebSocketSession socket,List<String> frames,
            RegisteredPricingProfiles costs,AgentExternalServicePolicyService.QuoteTarget target) throws Exception {
        exchangeCosts(handler,socket,frames,costs,target,()->{},"registerCosts",1,false);
    }
    public MeasuredCostProfile registerCosts(Wire handler,WebSocketSession socket,List<String> frames,
            RegisteredPricingProfiles costs,AgentExternalServicePolicyService.QuoteTarget target,Runnable afterCatalog) throws Exception {
        return exchangeCosts(handler,socket,frames,costs,target,afterCatalog,"registerCosts",1,true).profiles().getFirst();
    }
    public CostProfileReport refreshCosts(Wire handler,WebSocketSession socket,List<String> frames,
            RegisteredPricingProfiles costs,AgentExternalServicePolicyService.QuoteTarget target,Runnable afterCatalog,
            long emptySequence,boolean enabled) throws Exception {
        return exchangeCosts(handler,socket,frames,costs,target,afterCatalog,"refreshCosts",emptySequence,enabled);
    }
    private CostProfileReport exchangeCosts(Wire handler,WebSocketSession socket,List<String> frames,
            RegisteredPricingProfiles costs,AgentExternalServicePolicyService.QuoteTarget target,Runnable afterCatalog,
            String op,long emptySequence,boolean enabled) throws Exception {
        var tenant=(String)socket.getAttributes().get("tenantId");var client=(String)socket.getAttributes().get("clientId");
        var mapper=new tools.jackson.databind.ObjectMapper();
        var rows=call(map("op",op));
        CostProfileReport stored=null;
        for(int expectedProfiles:enabled?List.of(0,1):List.of(0)) {
            assertEquals(List.of("registration","done"),rows.stream().map(row->text(row,"kind")).toList());
            byte[] raw=Base64.getDecoder().decode(text(rows.getFirst(),"wireBase64"));
            var request=read(raw,null);assertEquals("agent.register",request.get("messageType"));
            var report=CostProfileReportJson.readWire(object(request.get("data")).get("pricingProfiles"));
            assertEquals(emptySequence+expectedProfiles,report.sequence());
            assertEquals(expectedProfiles,report.profiles().size());
            int before=frames.size();handler.raw(socket,new String(raw,StandardCharsets.UTF_8));
            // The adjacent capability index can carry decimal success rates. It is not an SM-C1 command.
            var replies=new HashMap<String,String>();
            for(String frame:frames.subList(before,frames.size())) {
                var reply=AgentMessageWire.decode(mapper.readValue(frame,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
                assertEquals(request.get("messageId"),reply.correlationId());
                assertEquals("E0",reply.code(),reply.messageType());
                assertNull(replies.put(reply.messageType(),frame));
            }
            assertEquals(Set.of("agent.registered","agent.capability.index"),replies.keySet());
            byte[] ack=replies.get("agent.registered").getBytes(StandardCharsets.UTF_8);
            var observed=costs.read(tenant,client,List.of(target),false).get(target.agent());
            assertNotNull(observed,"registered report must be readable before the next frame");
            stored=CostProfileReportJson.read(observed.canonical());assertEquals(report,stored);

            if(expectedProfiles==0)afterCatalog.run();
            rows=call(map("op","registrationAck","wireBase64",Base64.getEncoder().encodeToString(ack)));
        }
        assertEquals(List.of("done"),rows.stream().map(row->text(row,"kind")).toList());
        return stored;
    }
    final Process process;
    final BufferedWriter input;
    final BufferedReader output;
    final Path diagnostics;
    int sequence;
    public SkillManagementNodePeer(Path nodeScratch) throws Exception {
        String binary=System.getenv("CYF_SM_NODE_BIN"),entry=System.getenv("CYF_SM_NODE_PEER");
        assertNotNull(binary,"Required absolute CYF_SM_NODE_BIN; no skipped Node evidence");
        assertNotNull(entry,"Required absolute CYF_SM_NODE_PEER at pinned Runtime source");
        Path executable=Path.of(binary),script=Path.of(entry);
        assertTrue(executable.isAbsolute()&&Files.isExecutable(executable));assertTrue(script.isAbsolute()&&Files.isRegularFile(script));
        String entrySha=HexFormat.of().formatHex(AgentCommandCanonicalCodec.sha256(Files.readAllBytes(script)));
        assertEquals("ba6193b504f0b04fe0452798a940a91bb4d88ef0550e8312d81c57cb8a5a7f16",entrySha,"Pinned native Runtime peer input changed");
        System.out.println("CYF_SM_NODE_PEER entrySha256="+entrySha);
        diagnostics=nodeScratch.resolve("node-stderr.log");
        process=new ProcessBuilder(executable.toString(),script.toString()).redirectError(diagnostics.toFile()).start();
        input=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));
        output=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8));
    }
    public List<Map<String,Object>> call(Map<String,Object> operation) throws Exception {
        var request=new LinkedHashMap<>(operation);String id="java-control-"+(++sequence);request.put("id",id);
        input.write(json(request));input.newLine();input.flush();var rows=new ArrayList<Map<String,Object>>();
        while(true) {
            String line=output.readLine();assertNotNull(line,"Node peer exited; diagnostics="+diagnostics);
            var row=read(line.getBytes(StandardCharsets.UTF_8),null);rows.add(row);
            assertNotEquals("error",row.get("kind"),()->"Node rejected control: "+row);
            if("done".equals(row.get("kind"))){assertEquals(id,row.get("id"));return rows;}
        }
    }
    public void exchangeDiscussion(Wire handler,WebSocketSession session,List<String> frames,int start,
            Map<String,String> expected) throws Exception {
        var mapper=new tools.jackson.databind.ObjectMapper();
        var type=new tools.jackson.core.type.TypeReference<Map<String,Object>>(){};
        var pending=new HashMap<>(expected);
        int count=0;
        for(String outbound:List.copyOf(frames.subList(start,frames.size()))) {
            var message=AgentMessageWire.decode(mapper.readValue(outbound,type));
            assertEquals("chat.message",message.messageType());
            String dispatch=pending.remove(message.messageId());assertNotNull(dispatch);
            assertEquals(dispatch,message.data().get("dispatchId"));
            String raw=Base64.getEncoder().encodeToString(outbound.getBytes(StandardCharsets.UTF_8));
            count++;
            for(String status:List.of("received","duplicate")) {
                var rows=call(map("op","receiveChat","wireBase64",raw));
                assertEquals(List.of("chatAck","done"),rows.stream().map(r->text(r,"kind")).toList());
                assertEquals(count,((Number)rows.getFirst().get("pending")).intValue());
                byte[] ack=Base64.getDecoder().decode(text(rows.getFirst(),"wireBase64"));
                var event=AgentMessageWire.decode(mapper.readValue(ack,type));
                assertEquals("chat.dispatch.ack",event.messageType());assertEquals(message.messageId(),event.messageId());
                assertEquals(dispatch,event.data().get("dispatchId"));assertEquals(status,event.data().get("status"));
                int before=frames.size();handler.raw(session,new String(ack,StandardCharsets.UTF_8));
                assertEquals(before+1,frames.size());String reply=frames.get(before);
                var receipt=AgentMessageWire.decode(mapper.readValue(reply,type));
                assertEquals("chat.dispatch.receipt",receipt.messageType());assertEquals("E0",receipt.code());
                assertEquals(event.messageId(),receipt.correlationId());assertEquals(dispatch,receipt.data().get("dispatchId"));
                assertEquals(Boolean.TRUE,receipt.data().get("duplicateSafe"));
                assertEquals(1,call(map("op","confirmChat","wireBase64",Base64.getEncoder().encodeToString(
                        reply.getBytes(StandardCharsets.UTF_8)))).size());
            }
        }
        assertTrue(pending.isEmpty());
    }
    // One offline text turn per durable dispatch. Both the final and its delayed recovery
    // notification go through the registered handler; never construct a server receipt here.
    public Map<String,String> replyToDiscussions(Wire handler,WebSocketSession session,List<String> frames,
            Collection<String> dispatches,boolean formatText) throws Exception {
        var mapper=new tools.jackson.databind.ObjectMapper();
        var type=new tools.jackson.core.type.TypeReference<Map<String,Object>>(){};
        var batch=call(map("op",formatText?"formatChat":"drainChat"));
        assertEquals(2,batch.size());var replies=batch.getFirst();assertEquals("chatReplies",replies.get("kind"));
        int remaining=dispatches.size();assertEquals(remaining,((Number)replies.get("unconfirmed")).intValue());
        var saved=new HashMap<String,String>();var recovery=new HashSet<String>();
        for(Object encoded:(List<?>)replies.get("wire")) {
            byte[] raw=Base64.getDecoder().decode((String)encoded);
            var event=AgentMessageWire.decode(mapper.readValue(raw,type));
            String dispatch=text(event.data(),"dispatchId");assertTrue(dispatches.contains(dispatch));
            boolean ack="chat.dispatch.ack".equals(event.messageType());
            if(ack) {
                assertEquals("recovery_required",event.data().get("status"));assertTrue(saved.containsKey(dispatch));
                assertTrue(recovery.add(dispatch));
            } else {
                assertEquals("chat.message",event.messageType());assertFalse(saved.containsKey(dispatch));
                remaining--;
            }
            for(int attempt=0;attempt<(ack?1:2);attempt++) {
                int before=frames.size();handler.raw(session,new String(raw,StandardCharsets.UTF_8));
                assertEquals(before+1,frames.size());String reply=frames.get(before);
                var receipt=AgentMessageWire.decode(mapper.readValue(reply,type));
                assertEquals(ack?"chat.dispatch.receipt":"chat.message.receipt",receipt.messageType(),receipt.code());
                assertEquals("E0",receipt.code());assertEquals(event.messageId(),receipt.correlationId());
                var result=call(map("op",ack?"confirmChat":"confirmFinal","wireBase64",Base64.getEncoder().encodeToString(
                        reply.getBytes(StandardCharsets.UTF_8))));
                if(ack) {assertEquals(1,result.size());continue;}
                assertEquals(event.data().get("turnId"),receipt.data().get("turnId"));
                assertEquals(attempt==1,receipt.data().get("duplicate"));
                String id=text(receipt.data(),"persistedMessageId");
                if(attempt==0) saved.put(dispatch,id);else assertEquals(saved.get(dispatch),id);
                assertEquals(2,result.size());var row=result.getFirst();assertEquals("chatSaved",row.get("kind"));
                assertEquals(attempt==0?"confirmed":"duplicate",row.get("status"));assertEquals(id,row.get("messageId"));
                assertEquals("COMPLETED",row.get("state"));assertEquals("confirmed",row.get("persistence"));
                assertEquals(remaining,((Number)row.get("unconfirmed")).intValue());
            }
        }
        assertEquals(0,remaining);assertEquals(saved.keySet(),recovery);assertEquals(dispatches.size(),new HashSet<>(saved.values()).size());
        return saved;
    }
    public List<Map<String,Object>> receive(byte[] wire) throws Exception {
        return call(map("op","receive","wireBase64",Base64.getEncoder().encodeToString(wire)));
    }
    public static SkillCapabilityLookup.Catalog catalog(Map<String,Object> adapter) {
        validate("CapabilityAdapterInput",adapter);
        var parsed=SkillExecutionDeclaration.parse(adapter.get("skillExecution"));
        assertNotNull(parsed,"Runtime published an invalid skill declaration");
        return parsed;
    }
    @Override public void close() throws Exception {
        try {input.close();} finally {
            // Only our own child process is controlled. EOF normally terminates the bridge.
            if (!process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroy();process.waitFor();
            }
            output.close();assertEquals(0,process.exitValue(),"Node peer must exit cleanly");
        }
    }
}
