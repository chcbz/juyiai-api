package cn.jia.chat.service;

import cn.jia.agent.entity.AgentTaskFormalDeliveryViewDTO;
import cn.jia.agent.service.impl.team.core.TeamJson;
import cn.jia.chat.service.ChatDeliveryReviewContract.Scope;
import cn.jia.chat.service.ChatTaskDeliveryReviewReadService.Item;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** Owner-approved page only. No grants inferred from history, user metadata, a prior lead or a filename. */
final class TeamChatSources {
    private TeamChatSources() { }
    static Map<String,List<Item>> items(JdbcTemplate jdbc,Scope s,String task,List<AgentTaskFormalDeliveryViewDTO> page) {
        var args=new ArrayList<Object>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),task));
        page.forEach(d->args.add(d.getDeliveryId()));
        var sources=new HashMap<String,TeamChatService.DeliveryMetadata>();
        String ids=String.join(",",Collections.nCopies(page.size(),"?"));
        jdbc.query("""
            SELECT a.action_key,a.message_id,a.message_hash,a.request_hash,a.conversation_id,a.lifecycle_generation,m.content,m.metadata
              FROM chat_team_message a JOIN chat_bounty_binding b ON b.tenant_id=a.tenant_id AND b.client_id=a.client_id
                AND b.owner_jiacn=a.owner_jiacn AND b.task_id=a.task_id AND b.conversation_id=a.conversation_id
              JOIN chat_conversation c ON c.id=a.conversation_id AND c.lifecycle_generation=a.lifecycle_generation AND c.deleted_at IS NULL
                AND BINARY c.task_id=BINARY a.task_id AND BINARY c.jiacn=BINARY a.owner_jiacn AND BINARY c.client_id=BINARY a.client_id
                AND BINARY c.tenant_id=BINARY a.tenant_id AND BINARY c.conversation_scope_type=BINARY 'bounty'
                AND BINARY c.conversation_scope_key=BINARY CONCAT('task:',a.task_id) AND BINARY c.conversation_type=BINARY 'juyiting'
              JOIN chat_message m ON m.id=a.message_id AND BINARY m.conversation_id=BINARY CAST(c.id AS CHAR)
                AND BINARY m.tenant_id=BINARY a.tenant_id AND BINARY m.client_id=BINARY a.client_id AND BINARY m.jiacn=BINARY a.owner_jiacn
                AND BINARY m.conversation_type=BINARY 'juyiting' AND BINARY m.message_type=BINARY 'ASSISTANT' AND BINARY m.sender_type=BINARY 'agent'
             WHERE a.tenant_id=? AND a.client_id=? AND a.owner_jiacn=? AND a.task_id=? AND a.action_name='TEAM_DELIVERY_V1'
               AND a.action_key IN (
            """+ids+")",(org.springframework.jdbc.core.RowCallbackHandler) r->{
            var ref=new TeamChatStore.ThreadRef(r.getLong(5),r.getLong(6));
            var message=new TeamChatStore.Message(false,r.getString(7),r.getString(8));
            if (message.text()==null || message.metadata()==null || !message.hash(ref,r.getLong(2),r.getString(4),"{}").equals(r.getString(3))
                    || !TeamJson.digest(message.metadata()).equals(r.getString(4))) return;
            var m=TeamJson.read(message.metadata(),TeamChatService.DeliveryMetadata.class);
            if ("TEAM_DELIVERY_V1".equals(m.action()) && task.equals(m.taskId()) && r.getString(1).equals(m.deliveryRef().deliveryId()))
                sources.put(r.getString(1),m);
        },args.toArray());
        var result=new LinkedHashMap<String,List<Item>>();
        for (var d:page) {
            var m=sources.get(d.getDeliveryId());
            boolean valid=m!=null && verified(d,m);
            result.put(d.getDeliveryId(),d.getItems().stream().map(i->{
                boolean manifest=i.getArtifactId().equals(d.getManifestArtifactId()) && i.getArtifactVersion().equals(d.getManifestArtifactVersion());
                var source=manifest || !valid?null:Map.of("kind","FORMAL_ARTIFACT","sourceDeliveryId",d.getDeliveryId(),
                        "sourceArtifactId",i.getArtifactId(),"sourceArtifactVersion",i.getArtifactVersion().toString());
                return new Item(i.getArtifactId(),i.getArtifactVersion().toString(),i.getContentHash(),i.getPurpose(),manifest?"MANIFEST":"RESULT",
                        source,manifest || valid?null:"SOURCE_UNAVAILABLE",i.getDisplay());
            }).toList());
        }
        return result;
    }
    private static boolean verified(AgentTaskFormalDeliveryViewDTO d,TeamChatService.DeliveryMetadata m) {
        // Formal decisions increment deliveryVersion. Recompute the immutable submission digest with its original version.
        var pins=new TreeMap<String,List<String>>(TeamJson.UTF8);
        var ports=new TreeMap<String,String>();
        for (var i:d.getItems()) {
            if (pins.put(i.getArtifactId(),List.of(i.getArtifactId(),i.getArtifactVersion().toString(),i.getContentHash(),i.getPurpose()))!=null) return false;
            if (i.getArtifactId().equals(d.getManifestArtifactId())) {
                if (!i.getArtifactVersion().equals(d.getManifestArtifactVersion()) || !"manifest".equals(i.getPurpose())) return false;
            } else if (ports.put(i.getPurpose(),i.getArtifactId())!=null) return false;
        }
        var ref=m.deliveryRef();
        return m.taskId().equals(d.getTaskId()) && pins.containsKey(d.getManifestArtifactId()) && !ports.isEmpty() && ports.equals(m.artifactIdsByPort())
                && ref.batchSha256().equals(TeamJson.digest(List.of("hall-delivery-batch-v1",d.getTaskId(),d.getDeliveryId(),ref.deliveryVersion(),List.copyOf(pins.values()))));
    }
}
