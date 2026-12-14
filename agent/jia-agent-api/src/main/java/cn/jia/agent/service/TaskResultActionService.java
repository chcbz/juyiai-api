package cn.jia.agent.service;

/** Executes the sealed owner-side action on the original result, never a worker-supplied instruction. */
public interface TaskResultActionService {
    /** An authorized action awaits the owner device. Not a failed review attempt. */
    final class Pending extends RuntimeException {}
    record Artifact(String task,String execution,String conversation,String target,String output,String sha) {}
    boolean execute(PersonalWorkspaceExecutionService.OwnerScope owner,String order,String snapshot,Artifact artifact);
}
