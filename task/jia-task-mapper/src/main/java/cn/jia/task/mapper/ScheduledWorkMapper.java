package cn.jia.task.mapper;

import cn.jia.task.entity.ScheduledWorkRow;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import cn.jia.task.scheduling.ScheduleKey;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;

/** Explicit process partition on every operation, including discovery before ORDER/LIMIT. */
// SQL owns this table's process partition; avoid a second parser rewriting locking clauses.
@InterceptorIgnore(tenantLine = "true")
public interface ScheduledWorkMapper {
    void schedule(@Param("tenant") String tenant, @Param("key") ScheduleKey key,
            @Param("at") long at, @Param("replaceDeadline") boolean replaceDeadline);
    ScheduledWorkRow lock(@Param("tenant") String tenant, @Param("key") ScheduleKey key);
    boolean cursorAdvanced(@Param("tenant") String tenant, @Param("key") ScheduleKey key,
            @Param("scheduledAt") long scheduledAt);
    String ACTIVE_CLUSTER_CRON = "SELECT 1 FROM task_cron_schedule "
            + "WHERE tenant_id=#{tenant} AND client_id=#{client} AND handler=#{handler} AND target_node='' "
            + "AND enabled=1 AND next_fire_at IS NOT NULL "
            + "AND next_fire_at >= CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS SIGNED) - #{maxLagMillis}";
    @Select("SELECT EXISTS (" + ACTIVE_CLUSTER_CRON + ")")
    boolean clusterCronActive(@Param("tenant") String tenant, @Param("client") String client,
            @Param("handler") String handler, @Param("maxLagMillis") long maxLagMillis);
    // Recheck both the cursor and the DB clock even on repeated admission in one SqlSession.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(ACTIVE_CLUSTER_CRON + " FOR SHARE")
    Boolean lockActiveClusterCron(@Param("tenant") String tenant, @Param("client") String client,
            @Param("handler") String handler, @Param("maxLagMillis") long maxLagMillis);
    int retireOccurrence(@Param("row") ScheduledWorkRow row);
    int replace(@Param("row") ScheduledWorkRow row, @Param("expectedVersion") long expectedVersion);
    List<ScheduledWorkRow> due(@Param("tenant") String tenant, @Param("client") String client,
            @Param("node") String node, @Param("now") long now, @Param("limit") int limit,
            @Param("handlers") java.util.Set<String> handlers, @Param("included") boolean included);
    Long nextWake(@Param("tenant") String tenant, @Param("client") String client, @Param("node") String node);
    record LaneDelays(Long control, Long general) { }
    LaneDelays laneDelays(@Param("tenant") String tenant, @Param("client") String client,
            @Param("node") String node, @Param("handlers") java.util.Set<String> controls);
    Long nextDelay(@Param("tenant") String tenant, @Param("client") String client, @Param("node") String node,
            @Param("handlers") java.util.Set<String> handlers, @Param("included") boolean included);
    @Select("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS UNSIGNED)")
    long nowMillis();
}
