package cn.jia.agent.api;

import cn.jia.agent.service.*;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.position.PositionSkillException.require;

/** An ordinary managed installation, not a platform position or a cross-owner grant. */
@Service
final class ToolMakerInstallation {
    static final String KEY="tool-maker";
    private final InstalledSkillDescriptorLookup installed;
    private final SkillManagementMapper managed;
    ToolMakerInstallation(InstalledSkillDescriptorLookup installed,SkillManagementMapper managed){this.installed=installed;this.managed=managed;}
    void verify(SkillCapabilityLookup.Scope scope,String installation,String host,Map<?,?> sk){
        require(KEY.equals(sk.get("key")),403,"TOOL_MAKER_REQUIRED");
        var state=managed.lockState(scope.tenantId(),scope.clientId(),scope.agentId(),KEY);
        require(state!=null && Boolean.TRUE.equals(state.getDesiredEnabled()) && state.getPendingChangeId()==null && Objects.equals(sk.get("installationId"),state.getActiveInstallationId()),403,"TOOL_MAKER_REQUIRED");
        require(installed.readCurrent(scope).skills().stream().anyMatch(d->KEY.equals(d.skillKey()) && d.domainApi() && d.isInstructionOn(installation,host) && d.installationId().equals(sk.get("installationId")) && d.packageSha256().equals(sk.get("packageSha256"))),403,"TOOL_MAKER_REQUIRED");
    }
}
