package cn.jia.agent.service;

import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Order-owned action, executed on the original committed artifact before submission.
 * Only the owner-side skill sees private arguments, never the public worker. */
@Service
public class ToolResultActions {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final int MAX_BYTES=65536;
    private final PersonalWorkspaceExecutionService executions;
    private final MessageSendSkill messages;

    public ToolResultActions(PersonalWorkspaceExecutionService executions,MessageSendSkill messages) {
        this.executions=executions;
        this.messages=messages;
    }
    public record Action(String skill,String agent,String title,Map<String,String> parameters,long deadline) {
        @Override public String toString(){return "Action[redacted]";}
    }
    public record Artifact(String task,String execution,String conversation,String target,String output,String sha) {}

    public static Map<String,String> decode(String json) {
        return json==null?null:JSON.readValue(json,new tools.jackson.core.type.TypeReference<Map<String,String>>(){});
    }
    public static void validate(String skill,Map<String,String> parameters) {
        if(skill==null){
            require(parameters==null,400,"UNEXPECTED_TOOL_PARAMETERS");
            return;
        }
        require(MessageSendSkill.KEY.equals(skill),400,"INVALID_RESULT_SKILL");
        require(parameters!=null && parameters.keySet().equals(Set.of("channel","account"))
                && parameters.get("channel")!=null && MessageSendSkill.valid(parameters.get("channel"),parameters.get("account")),400,"INVALID_ACCOUNT");
    }
    public boolean execute(OwnerScope owner,String order,String snapshot,Artifact artifact) {
        var action=JSON.readValue(snapshot,Action.class);
        var args=action.parameters();
        try {
            validate(action.skill(),args);
            String content=read(owner,artifact);
            if(content==null)return false;
            var scope=new SkillCapabilityLookup.Scope(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),action.agent());
            var msg=new MessageSendSkill.Message(args.get("channel"),args.get("account"),action.title(),content);
            var ticket=messages.taskResult(scope,order,msg,action.deadline());
            var status=messages.dispatch(ticket).status();
            // A concurrent worker must not close the order while the original claim is in flight.
            if("SENDING".equals(status))throw new IllegalStateException("RESULT_ACTION_IN_PROGRESS");
            return "ACCEPTED".equals(status);
        } catch(PositionSkillException denied) {
            if(denied.status()>=500)throw denied;
            return false;
        } catch(IOException failure) {throw new java.io.UncheckedIOException(failure);}
    }
    String read(OwnerScope owner,Artifact a) throws IOException {
        if(a.execution()==null || a.output()==null || a.sha()==null || a.target()==null || a.conversation()==null)return null;
        var e=executions.get(owner,a.execution());
        if(e==null || !a.execution().equals(e.executionId()) || !a.task().equals(e.taskId()) || e.runId()==null
                || !a.target().equals(e.targetAgentId()) || !a.conversation().equals(e.conversationId())
                || !"CONVERSATION".equals(e.executionMode())
                || !("OUTPUT_COMMITTED".equals(e.state()) || "RESULT_COMMITTED".equals(e.state())))return null;
        try(var output=executions.openConversationOutput(owner,a.execution(),e.runId(),a.output())) {
            if(!a.execution().equals(output.executionId()) || !a.output().equals(output.outputId())
                    || !a.sha().equals(output.sha256()) || !("text/plain".equals(output.contentMimeType()) || "text/markdown".equals(output.contentMimeType()))
                    || output.byteLength()<=0 || output.byteLength()>MAX_BYTES)return null;
            byte[] bytes=output.content().readNBytes(MAX_BYTES+1);
            if(bytes.length!=output.byteLength())return null;
            String text=UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return !text.isBlank() && a.sha().equals(hash(text))?text:null;
        }
    }
}
