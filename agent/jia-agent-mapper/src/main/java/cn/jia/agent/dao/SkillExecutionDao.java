package cn.jia.agent.dao;

import cn.jia.agent.entity.SkillExecutionEntity;

/** Data access only; runtime fencing, ACL and paired PWE transaction belong to the service. */
public interface SkillExecutionDao {
    int activity(String tenant,String client,String owner,String task,String execution,long fence,long seq,boolean waiting,long now);
    String snapshotDigest(String tenant,String client,String owner,String execution);
    void insertReady(SkillExecutionEntity row);
    SkillExecutionEntity find(String tenant, String client, String owner, String execution);
    SkillExecutionEntity lock(String tenant, String client, String owner, String execution);
    int bindTaskSkill(String tenant,String client,String owner,String execution,String snapshot,long version,String binding,long now);
    boolean compareAndSet(SkillExecutionEntity row, long expectedVersion, String expectedPhase);
}
