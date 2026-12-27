package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.PersonalWorkspaceDao;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.service.*;
import cn.jia.agent.team.*;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

/** Reuse the existing root-locked input catalogue (active owner file, relation and immutable version). */
@Service
public class TeamMaterials {
    public record Facts(long version,long revision,String requirement,String catalogue,
                        List<AgentTaskExecutionGrantService.AuthorizedInput> inputs) {
        public List<TeamPlan.Source> select(Map<String,Object> request) {
            if (decimal(request,"taskVersion")!=version || decimal(request,"requirementRevision")!=revision) throw stale();
            return items(request,"sources").stream().map(row->{
                var input=inputs.stream().filter(i->i.fileId().equals(text(row,"fileId")) && i.version()==decimal(row,"version")
                        && i.contentHash().equals(text(row,"sha256"))).findFirst().orElseThrow(TeamFailure::stale);
                return new TeamPlan.Source(text(row,"slot"),input.fileId(),String.valueOf(input.version()),input.contentHash(),(int)input.byteLength());
            }).toList();
        }
    }
    private final AgentTaskExecutionGrantService grants;
    private final AgentTaskRequirementSnapshotService requirements;
    private final PersonalWorkspaceDao workspace;
    public TeamMaterials(AgentTaskExecutionGrantService grants,AgentTaskRequirementSnapshotService requirements,PersonalWorkspaceDao workspace) {
        this.grants=grants; this.requirements=requirements; this.workspace=workspace;
    }
    public Facts facts(TeamScope s,AgentTaskMetaEntity root) {
        try {
            var current=requirements.readCurrentWithinLockedTask(s.owner(),s.taskId(),root);
            var all=grants.snapshotTaskInputsWithinLockedTask(s.owner(),s.taskId());
            if (current==null || !s.taskId().equals(current.taskId()) || current.taskVersion()!=root.getTaskVersion()
                    || current.requirementRevision()<1 || !current.sha256().matches("[0-9a-f]{64}")
                    || !all.digest().matches("[0-9a-f]{64}") || current.confirmedScope()!=null
                    && !all.digest().equals(current.confirmedScope().inputSnapshotDigest())) throw stale();
            var allowed=all.inputs().stream().filter(i->Set.of("INPUT","REFERENCE").contains(i.purpose())
                    && i.byteLength()>=1 && i.byteLength()<=32768 && i.version()>0 && TeamPlan.id(i.fileId())
                    && i.contentHash().matches("[0-9a-f]{64}")
                    && i.contentMimeType().matches("(?i)text/(plain|markdown)(;\\s*charset=utf-8)?")).toList();
            return new Facts(current.taskVersion(),current.requirementRevision(),current.sha256(),all.digest(),allowed);
        } catch (AgentTaskExecutionGrantException | AgentTaskRequirementReadException changed) { throw stale(); }
    }
    public List<Map<String,String>> files(TeamScope s,Facts facts) {
        return facts.inputs().stream().map(i->{
            var file=workspace.findFile(s.tenantId(),s.clientId(),s.ownerJiacn(),i.fileId());
            if (file==null || !s.tenantId().equals(file.getTenantId()) || !s.clientId().equals(file.getClientId())
                    || !s.ownerJiacn().equals(file.getOwnerJiacn()) || !i.fileId().equals(file.getFileId()) || !"ACTIVE".equals(file.getState())) throw stale();
            return Map.of("fileId",i.fileId(),"version",String.valueOf(i.version()),"sha256",i.contentHash(),"name",file.getDisplayName());
        }).toList();
    }
    public void freeze(TeamScope s,Facts facts) {
        var frozen=requirements.freezeCurrent(s.owner(),s.taskId(),facts.revision());
        if (frozen==null || !s.tenantId().equals(frozen.tenantId()) || !s.clientId().equals(frozen.clientId())
                || !s.ownerJiacn().equals(frozen.ownerJiacn()) || !s.taskId().equals(frozen.taskId())
                || frozen.revision()!=facts.revision() || !facts.requirement().equals(frozen.sha256())) throw stale();
    }
}
