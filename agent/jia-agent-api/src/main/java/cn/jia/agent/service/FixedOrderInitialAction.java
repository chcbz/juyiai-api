package cn.jia.agent.service;

/** Internal order provenance. A routing hint is never authority to execute or spend. */
public interface FixedOrderInitialAction {
    String KEY_PREFIX="fixed-tool-";
    static boolean candidate(String action){return action!=null && action.matches("ASSIGN_AND_START:"+KEY_PREFIX+"[0-9a-f]{64}");}
    NativeTaskPreparation.Intent requirePending(AgentTaskExecutionGrantService.Scope scope,String task,String agent,String action);
}
