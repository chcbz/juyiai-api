package cn.jia.agent.api;

import cn.jia.agent.dao.AgentExternalServicePolicyDao;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import static cn.jia.agent.position.PositionSkillException.require;

/** Read-only preflight. Never creates a task, changes an external policy, or reserves a wallet. */
@Service
final class QuickToolPublicationCheck {
    private final AgentExternalServicePolicyDao agents;
    private final InstalledSkillDescriptorLookup installations;
    QuickToolPublicationCheck(AgentExternalServicePolicyDao agents, InstalledSkillDescriptorLookup installations){
        this.agents=agents;this.installations=installations;
    }
    private cn.jia.agent.skill.SkillManagementService catalog;
    private cn.jia.economy.task.FixedOfferAvailability billing;
    @org.springframework.beans.factory.annotation.Autowired void setSources(cn.jia.agent.skill.SkillManagementService catalog,cn.jia.economy.task.FixedOfferAvailability billing){this.catalog=catalog;this.billing=billing;}
    cn.jia.agent.service.NativeTaskPreparation.Instruction requireCandidate(QuickToolMapper.Owner author,Map<?,?> doc){
        String agent=(String)doc.get("agentId"), skill=(String)doc.get("skillKey");
        var candidates=agents.selected(author.tenant(),author.client(),author.owner(),List.of(agent),true);
        require(candidates.size()==1 && agent.equals(candidates.getFirst().agent()),409,"EXECUTOR_NOT_PUBLIC");
        var candidate=candidates.getFirst();
        // The picker permits the author's own agent even when private; publication does not.
        var policy=agents.latestForUpdate(author.tenant(),author.client(),agent,candidate.binding());
        require(policy!=null && Boolean.TRUE.equals(policy.getEnabled()) && Objects.equals(candidate.provider(),policy.getProviderOwnerJiacn()),409,"EXECUTOR_NOT_PUBLIC");
        var scope=new SkillCapabilityLookup.Scope(author.tenant(),author.client(),candidate.provider(),agent);
        var matches=installations.readCurrent(scope).skills().stream().filter(d->skill.equals(d.skillKey()) && d.verifiedNative() && !d.domainApi() && d.manifestSha256()==null).toList();
        require(matches.size()==1,409,"PUBLISHED_SKILL_UNAVAILABLE");var d=matches.getFirst();
        require(catalog.citableSkillPurposes(scope.tenantId(),scope.clientId(),agent).stream().anyMatch(f->f.available() && "INSTRUCTION".equals(f.kind()) && d.installationId().equals(f.installationId()) && skill.equals(f.skillKey()) && d.skillVersion().equals(f.skillVersion())),409,"PUBLISHED_SKILL_UNAVAILABLE");
        require(billing.available(new cn.jia.economy.service.EconomyScope(scope.tenantId(),scope.clientId())),409,"FIXED_OFFER_UNAVAILABLE");
        return new cn.jia.agent.service.NativeTaskPreparation.Instruction(d.installationId(),d.skillKey(),d.skillVersion(),d.packageSha256(),d.instructionPolicy());
    }
}
