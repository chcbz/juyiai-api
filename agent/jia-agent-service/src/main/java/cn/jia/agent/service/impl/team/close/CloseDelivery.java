package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamAccess.Delivery;
import cn.jia.agent.team.TeamState.Current;
import org.springframework.beans.factory.ObjectProvider;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.id;
import static cn.jia.agent.service.impl.team.close.CloseProof.*;
import static cn.jia.agent.service.impl.team.close.CloseRows.check;

/** Only FINAL outputs become task artifacts. Original drafts and execution evidence remain private. */
final class CloseDelivery {
    private final CloseRows rows;
    private final AgentTaskArtifactDao artifacts;
    private final AgentTaskFormalDeliveryDao deliveries;
    private final ObjectProvider<TeamReview.Thread> thread;
    CloseDelivery(CloseRows rows,AgentTaskArtifactDao artifacts,AgentTaskFormalDeliveryDao deliveries,ObjectProvider<TeamReview.Thread> thread) {
        this.rows=rows; this.artifacts=artifacts; this.deliveries=deliveries; this.thread=thread;
    }
    record Pin(String port,String artifact,String hash,int size,String mime,String sourceDelivery,String sourceRef) {}
    record Kept(String delivery,String work,String producer,Pin pin) { String port(){return pin.port();} }
    record Batch(String plan,long generation,long assignment,long allocation,String allocationDigest,String work,String execution,
                 String run,String receipt,String input,String binding,String evidence,Delivery delivery,List<Pin> pins) {
        Map<String,String> results() {
            var map=new TreeMap<String,String>();
            for (var p:pins) if (!"manifest".equals(p.port())) check(map.put(p.port(),p.artifact())==null);
            return Map.copyOf(map);
        }
        Pin manifest() { return pins.getLast(); }
    }
    private TeamReview.Thread chat() {
        var t=thread.getIfUnique(); if (t==null) throw unavailable(); return t;
    }
    static String batchDigest(String task,String id,String version,List<Pin> pins) {
        var items=pins.stream().sorted(Comparator.comparing(Pin::artifact,UTF8))
                .map(p->List.of(p.artifact(),"1",p.hash(),p.port())).toList();
        return digest(List.of("hall-delivery-batch-v1",task,id,version,items));
    }
    private Pin publish(Current c,Seal seal,String port,byte[] bytes,String mime,String from,String ref,long now) {
        var s=c.scope(); var a=new AgentTaskArtifactDTO();
        a.setTaskId(s.taskId()); a.setWorkItemId(seal.workItemId()); a.setProducerAgentId(c.frozen().plan().lead().agentId());
        a.setArtifactId(id("ta_")); a.setArtifactVersion(1); a.setArtifactType("document"); a.setTitle(port);
        a.setVisibility("private"); a.setContent(text(bytes)); a.setContentHash(sha(bytes)); a.setCreatedAt(now);
        check(artifacts.insert(s.tenantId(),s.clientId(),s.ownerJiacn(),a)==1);
        return new Pin(port,a.getArtifactId(),a.getContentHash(),bytes.length,mime,from,ref);
    }
    Batch submit(Current c,Seal seal,List<Asset> inputs,long now) {
        var s=c.scope(); var r=c.run(); var plan=c.frozen().plan();
        var latest=deliveries.findLatestTaskForUpdate(s.tenantId(),s.clientId(),s.taskId());
        check(latest==null || "changes_requested".equals(latest.getState()) && latest.getDeliveryId().startsWith("td_"));
        var files=new TreeMap<String,Asset>();
        for (var a:inputs) if ("RETAINED".equals(a.kind())) check(files.put(a.port(),a)==null);
        for (var a:seal.outputs()) check(files.put(a.port(),a)==null);
        check(List.copyOf(files.keySet()).equals(sink(plan).outputs()));
        var pins=new ArrayList<Pin>();
        files.forEach((port,a)->pins.add(publish(c,seal,port,a.bytes(),a.mime(),a.deliveryId(),a.refId(),now)));
        var manifest=canonical(Map.of("schema","team-2","items",List.copyOf(pins),"generation",""+r.generation(),"planId",r.planId()));
        var m=publish(c,seal,"manifest",manifest.getBytes(UTF_8),"application/json","",seal.receiptId(),now);
        pins.add(m);
        String delivery=id("td_");
        var pointer=new Delivery(delivery,"1",batchDigest(s.taskId(),delivery,"1",pins));
        var batch=new Batch(r.planId(),r.generation(),r.assignmentRevision(),r.allocationRevision(),r.allocationDigest(),seal.workItemId(),
                seal.executionId(),seal.runId(),seal.receiptId(),seal.inputDigest(),seal.bindingDigest(),digest(seal.evidence()),pointer,List.copyOf(pins));
        var row=new AgentTaskFormalDeliveryEntity().setTaskId(s.taskId()).setWorkItemId(batch.work()).setDeliveryId(delivery)
                .setRevision(latest==null?1L:Math.incrementExact(latest.getRevision())).setSupersedesDeliveryId(latest==null?null:latest.getDeliveryId())
                .setProducerAgentId(plan.lead().agentId()).setRunId(batch.run()).setSummary("团队正式交付").setState("submitted")
                .setSubmissionDigest(digest(batch)).setManifestArtifactId(m.artifact()).setManifestArtifactVersion(1).setSubmittedAt(now).setVersion(0L);
        check(deliveries.insert(s.tenantId(),s.clientId(),row)==1);
        int order=0;
        for (var p:pins) check(deliveries.insertItem(s.tenantId(),s.clientId(),new AgentTaskFormalDeliveryItemEntity()
                .setDeliveryId(delivery).setArtifactId(p.artifact()).setArtifactVersion(1).setContentHash(p.hash()).setPurpose(p.port()).setItemOrder(order++))==1);
        rows.put(s,r.generation(),"FINAL_PROOF",delivery,batch);
        rows.bindDelivery(s,delivery,row.getSubmissionDigest());
        return batch;
    }
    void link(Current c,Batch batch) { chat().submitted(c,batch.delivery(),batch.results()); }
    private byte[] bytes(TeamScope s,String work,String producer,Pin p) {
        var a=artifacts.findLatestVersionForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),p.artifact());
        check(a!=null && work.equals(a.getWorkItemId()) && producer.equals(a.getProducerAgentId()) && p.artifact().equals(a.getArtifactId())
                && a.getArtifactVersion()==1 && "private".equals(a.getVisibility()) && p.hash().equals(a.getContentHash()) && a.getContent()!=null);
        var bytes=a.getContent().getBytes(UTF_8);
        check(bytes.length==p.size() && sha(bytes).equals(p.hash())); return bytes;
    }
    Asset retained(Current c,Kept k) {
        var s=c.scope(); var p=k.pin();
        var d=deliveries.findForUpdate(s.tenantId(),s.clientId(),k.delivery());
        check(d!=null && s.taskId().equals(d.getTaskId()) && "changes_requested".equals(d.getState()) && d.getVersion()==2
                && k.work().equals(d.getWorkItemId()) && k.producer().equals(d.getProducerAgentId())
                && k.producer().equals(c.frozen().plan().lead().agentId()) && sink(c.frozen().plan()).outputs().contains(p.port()));
        check(deliveries.listItems(s.tenantId(),s.clientId(),k.delivery()).stream().filter(i->matches(i,p)).count()==1);
        return new Asset(p.artifact(),"RETAINED","1",p.mime(),bytes(s,k.work(),k.producer(),p),p.port(),k.delivery());
    }
    List<Kept> freeze(Current c,Batch batch,List<String> mutable) {
        return batch.pins().stream().filter(p->!"manifest".equals(p.port()) && !mutable.contains(p.port()))
                .map(p->new Kept(batch.delivery().deliveryId(),batch.work(),c.frozen().plan().lead().agentId(),p)).toList();
    }
    private static boolean matches(AgentTaskFormalDeliveryItemEntity i,Pin p) {
        return p.artifact().equals(i.getArtifactId()) && i.getArtifactVersion()==1 && p.hash().equals(i.getContentHash()) && p.port().equals(i.getPurpose());
    }
    Batch current(Current c,Delivery pointer) {
        return verified(c,pointer,false,(pin,bytes)->{});
    }
    Map<String,Object> results(Current c,Delivery pointer,boolean accepted) {
        var items=new ArrayList<Map<String,String>>();
        verified(c,pointer,accepted,(pin,content)->{
            if ("manifest".equals(pin.port())) return;
            check(content.length<=32768);
            items.add(Map.of("artifactId",pin.artifact(),"artifactVersion","1","contentHash",pin.hash(),
                    "purpose",pin.port(),"text",text(content)));
        });
        return Map.of("schema","team-2","taskId",c.scope().taskId(),"deliveryId",pointer.deliveryId(),"items",items);
    }
    // Acceptance advances the review row, not the immutable submitted bytes or signed pointer.
    private Batch verified(Current c,Delivery pointer,boolean accepted,java.util.function.BiConsumer<Pin,byte[]> collect) {
        var r=c.run(); var s=c.scope(); var plan=c.frozen().plan();
        var d=deliveries.findLatestTaskForUpdate(s.tenantId(),s.clientId(),s.taskId());
        var b=rows.get(s,r.generation(),"FINAL_PROOF",pointer.deliveryId(),Batch.class);
        check(d!=null && b!=null && (accepted?"accepted":"submitted").equals(d.getState())
                && d.getVersion()==(accepted?2:1) && "1".equals(pointer.deliveryVersion())
                && pointer.equals(b.delivery()) && pointer.deliveryId().equals(d.getDeliveryId()) && digest(b).equals(d.getSubmissionDigest())
                && b.work().equals(c.ref(sink(plan).nodeId()).workItemId()) && b.work().equals(d.getWorkItemId()) && b.run().equals(d.getRunId())
                && plan.lead().agentId().equals(d.getProducerAgentId()) && b.plan().equals(r.planId()) && b.generation()==r.generation()
                && b.assignment()==r.assignmentRevision() && b.allocation()==r.allocationRevision() && b.allocationDigest().equals(r.allocationDigest())
                && b.manifest().artifact().equals(d.getManifestArtifactId()) && d.getManifestArtifactVersion()==1
                && b.results().keySet().equals(Set.copyOf(sink(plan).outputs())) && pointer.batchSha256().equals(batchDigest(s.taskId(),d.getDeliveryId(),"1",b.pins())));
        var items=deliveries.listItems(s.tenantId(),s.clientId(),d.getDeliveryId());
        check(items.size()==b.pins().size());
        for (int i=0;i<items.size();i++) {
            var p=b.pins().get(i); check(matches(items.get(i),p) && items.get(i).getItemOrder()==i);
            collect.accept(p,bytes(s,b.work(),d.getProducerAgentId(),p));
        }
        var w=rows.item(c,sink(plan).nodeId(),accepted?"completed":"submitted");
        check(d.getManifestArtifactId().equals(w.getResultArtifactId()) && Objects.equals(d.getSubmittedAt(),w.getSubmittedAt()));
        check(chat().complete(c,pointer,b.results()));
        return b;
    }
    void review(TeamScope s,String id,boolean accept,String reason,long now) {
        check(deliveries.reviewByVersion(s.tenantId(),s.clientId(),id,"submitted",1L,accept?"accepted":"changes_requested",
                s.ownerJiacn(),reason,now)==1);
    }
    private Map<String,Object> display(TeamScope s,AgentTaskFormalDeliveryEntity d,boolean complete) {
        var items=new ArrayList<Object>(); var pins=new ArrayList<Pin>();
        for (var i:deliveries.listItems(s.tenantId(),s.clientId(),d.getDeliveryId())) {
            boolean manifest=d.getManifestArtifactId().equals(i.getArtifactId());
            var a=artifacts.findVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),i.getArtifactId(),i.getArtifactVersion());
            boolean valid=a!=null && a.getContent()!=null && d.getWorkItemId().equals(a.getWorkItemId()) && d.getProducerAgentId().equals(a.getProducerAgentId())
                    && "private".equals(a.getVisibility()) && i.getContentHash().equals(a.getContentHash()) && i.getContentHash().equals(sha(a.getContent().getBytes(UTF_8)));
            var item=new LinkedHashMap<String,Object>();
            item.put("artifactId",i.getArtifactId()); item.put("artifactVersion",""+i.getArtifactVersion()); item.put("contentHash",i.getContentHash());
            item.put("purpose",i.getPurpose()); item.put("displayRole",manifest?"MANIFEST":"RESULT");
            item.put("display",valid?new AgentTaskFormalDeliveryItemDTO.Display(a.getTitle(),"text/plain",(long)a.getContent().getBytes(UTF_8).length,null):null);
            item.put("source",manifest || !valid?null:Map.of("kind","FORMAL_ARTIFACT","sourceDeliveryId",d.getDeliveryId(),
                    "sourceArtifactId",i.getArtifactId(),"sourceArtifactVersion",""+i.getArtifactVersion()));
            item.put("unavailableReason",manifest || valid?null:"SOURCE_UNAVAILABLE"); items.add(item);
            pins.add(new Pin(i.getPurpose(),i.getArtifactId(),i.getContentHash(),0,"","",""));
            complete &=valid;
        }
        return Map.of("deliveryId",d.getDeliveryId(),"deliveryVersion",""+d.getVersion(),"state",d.getState().toUpperCase(Locale.ROOT),
                "batchSha256",batchDigest(s.taskId(),d.getDeliveryId(),""+d.getVersion(),pins),"summary",d.getSummary(),"submittedAt",d.getSubmittedAt(),
                "items",items,"allowedActions",complete?List.of("VIEW","ACCEPT"):List.of("VIEW"));
    }
    Map<String,Object> context(Current c,AgentTaskMetaEntity root,Optional<Delivery> pointer) {
        var s=c.scope(); var r=c.run(); var out=new LinkedHashMap<String,Object>();
        out.put("schemaVersion",3); out.put("taskId",s.taskId()); out.put("taskVersion",""+root.getTaskVersion());
        out.put("taskState",root.getRewardStatus().toUpperCase(Locale.ROOT)); out.put("assignmentRevision",""+r.assignmentRevision());
        out.put("planId",r.planId()); out.put("allocationRevision",""+r.allocationRevision()); out.put("allocationDigest",r.allocationDigest());
        out.put("pendingOperation",null); out.put("currentDelivery",null); var history=new ArrayList<Object>();
        for (var d:deliveries.listTaskDeliveries(s.tenantId(),s.clientId(),s.taskId(),100)) {
            if (pointer.isPresent() && pointer.get().deliveryId().equals(d.getDeliveryId()) && !"changes_requested".equals(d.getState())) {
                boolean accept=false;
                if ("reviewing".equals(root.getRewardStatus()) && "HELD".equals(r.holdState())) {
                    try { current(c,pointer.get()); accept=true; }
                    catch (TeamFailure incomplete) { if (!"PLAN_STALE".equals(incomplete.code())) throw incomplete; }
                }
                out.put("currentDelivery",display(s,d,accept));
            } else history.add(display(s,d,false));
        }
        out.put("history",history); return out;
    }
}
