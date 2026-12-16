package cn.jia.agent.service;

/** Only the tool owner module can authorize a draft under the chat admission transaction. */
public interface PrivateDraftAuthority {
    enum Result { CURRENT, UNAVAILABLE, CHANGED }
    boolean owned(PersonalWorkspaceExecutionService.OwnerScope owner,String code);
    Result check(PersonalWorkspaceExecutionService.OwnerScope owner, SkillExecutionService.DraftLimit limit, boolean replay);
}
