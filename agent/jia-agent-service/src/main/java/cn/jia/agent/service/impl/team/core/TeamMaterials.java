package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.PersonalWorkspaceDao;
import cn.jia.agent.dao.PersonalWorkspaceTaskLinkDao;
import cn.jia.agent.entity.PersonalWorkspaceFileEntity;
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
    private final PersonalWorkspaceTaskLinkDao links;
    public TeamMaterials(AgentTaskExecutionGrantService grants,AgentTaskRequirementSnapshotService requirements,PersonalWorkspaceDao workspace,
                         PersonalWorkspaceTaskLinkDao links) {
        this.grants=grants; this.requirements=requirements; this.workspace=workspace; this.links=links;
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
                    && textMime(i.contentMimeType()) && transferable(s,i.fileId(),workspace.lockFile(s.tenantId(),s.clientId(),s.ownerJiacn(),i.fileId()))).toList();
            return new Facts(current.taskVersion(),current.requirementRevision(),current.sha256(),all.digest(),allowed);
        } catch (AgentTaskExecutionGrantException | AgentTaskRequirementReadException changed) { throw stale(); }
    }
    private static boolean textMime(String mime) {
        return mime!=null && mime.matches("(?i)text/(plain|markdown)(;\\s*charset=utf-8)?");
    }
    // An earlier agent delivery is not proof of permission to transfer it to another provider.
    private static boolean transferable(TeamScope s,String id,PersonalWorkspaceFileEntity file) {
        return file!=null && s.tenantId().equals(file.getTenantId()) && s.clientId().equals(file.getClientId())
                && s.ownerJiacn().equals(file.getOwnerJiacn()) && id.equals(file.getFileId()) && "ACTIVE".equals(file.getState())
                && "UPLOAD".equals(file.getSourceKind()) && "USER_UPLOAD".equals(file.getOriginKind());
    }
    /** Live check only the node's own raw inputs. A FINAL with no raw source must not reopen either file. */
    public void requireInputs(TeamScope s,TeamPlan plan,String nodeId) {
        var allowed=plan.node(nodeId).sources();
        for (var source:plan.sources().stream().filter(i->allowed.contains(i.slot())).sorted(Comparator.comparing(TeamPlan.Source::fileId)).toList()) {
            String id=source.fileId(); int version=Integer.parseInt(source.version());
            if (!transferable(s,id,workspace.lockFile(s.tenantId(),s.clientId(),s.ownerJiacn(),id))
                    || !links.hasActiveExecutionInputLink(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),id,version)) throw stale();
            var row=workspace.findVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),id,version);
            if (row==null || !s.tenantId().equals(row.getTenantId()) || !s.clientId().equals(row.getClientId())
                    || !s.ownerJiacn().equals(row.getOwnerJiacn()) || !id.equals(row.getFileId()) || !Objects.equals(version,row.getVersion())
                    || !source.sha256().equals(row.getContentHash()) || !Objects.equals((long)source.byteLength(),row.getByteLength())
                    || !textMime(row.getContentMimeType())) throw stale();
        }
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
