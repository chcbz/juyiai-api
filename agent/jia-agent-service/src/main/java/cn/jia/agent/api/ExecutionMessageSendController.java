package cn.jia.agent.api;

import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.service.SkillExecutionService;
import cn.jia.agent.service.PositionAuthority;
import cn.jia.core.entity.JsonRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/internal/agent/executions/{e}/runs/{r}/business/message-send")
public final class ExecutionMessageSendController extends RunningExecutionEndpoint {
    private final PrivateToolCallReceipts receipts;
    private final InstalledDomainAuthority authority;
    private final MessageSendSkill skill;
    ExecutionMessageSendController(SkillExecutionService executions,PrivateToolCallReceipts receipts,
                                   InstalledDomainAuthority authority,MessageSendSkill skill) {
        super(executions);this.receipts=receipts;this.authority=authority;this.skill=skill;
    }
    public record Input(MessageSendSkill.Message payload,String snapshotSha256,Fence fence) implements BoundInput {}
    @PostMapping("/{verb:commit|receipt}")
    public ResponseEntity<?> invoke(@PathVariable String e,@PathVariable String r,@PathVariable String verb,
                                    @RequestBody JsonRequest<Input> request,Authentication auth) {
        var c=call(auth,e,r,request);
        var ticket=executions.withRunningSkills(c.actor(),e,r,c.fence(),c.snapshot(),grant->{
            var a=grant.subject();require(a.ownerJiacn().equals(a.executorOwnerJiacn()),403,"DOMAIN_OWNER_REQUIRED");
            var rows=ExecutionSkillSelection.bound(c,grant.selections(),receipts);
            require(rows.size()==1 && !Boolean.FALSE.equals(rows.getFirst().get("domainApi"))
                    && rows.getFirst().get("skill") instanceof Map<?,?> selected && MessageSendSkill.KEY.equals(selected.get("key")),403,"SKILL_REQUIRED");
            var sk=(Map<?,?>)rows.getFirst().get("skill");
            authority.requireCurrentChoice(new PositionAuthority.Scope(a.tenantId(),a.clientId(),a.ownerJiacn()),a.agentId(),grant.installation(),grant.host(),rows.getFirst());
            var selection=new MessageSendSkill.Selection(grant.installation(),grant.host(),(String)sk.get("installationId"),(String)sk.get("packageSha256"));
            return skill.execution(new Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId()),e,selection,c.input().payload(),"receipt".equals(verb));
        });
        return ok(skill.dispatch(ticket));
    }
}
