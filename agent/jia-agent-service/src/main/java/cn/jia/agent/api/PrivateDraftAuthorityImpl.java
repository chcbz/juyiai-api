package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope;
import cn.jia.agent.service.PrivateDraftAuthority;
import cn.jia.agent.service.SkillExecutionService.DraftLimit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PrivateDraftAuthorityImpl implements PrivateDraftAuthority {
    private final QuickToolMapper tools;
    public PrivateDraftAuthorityImpl(QuickToolMapper tools) { this.tools = tools; }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean owned(OwnerScope owner,String code) {
        var row=tools.lockOwnedDraft(new QuickToolMapper.Owner(owner.tenantId(),owner.clientId(),owner.ownerJiacn()),code);
        return row!=null && code.equals(row.code());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Result check(OwnerScope owner, DraftLimit limit, boolean replay) {
        var row = tools.lockOwnedDraft(new QuickToolMapper.Owner(owner.tenantId(), owner.clientId(), owner.ownerJiacn()), limit.code());
        if (row == null || !limit.code().equals(row.code())) return Result.UNAVAILABLE;
        // A replay after our own edit checks ownership, never regenerates the frozen digest.
        if (!replay && (row.revision() != limit.revision() || !limit.draftSha().equals(
                PublishedToolOrders.draftSha(row.code(), row.revision(), row.document())))) return Result.CHANGED;
        return Result.CURRENT;
    }
}
