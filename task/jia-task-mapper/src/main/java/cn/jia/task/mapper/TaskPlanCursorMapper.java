package cn.jia.task.mapper;

import cn.jia.task.entity.TaskPlanEntity;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** The parent lock serializes calendar reads, edits and scheduled projections in this order. */
@InterceptorIgnore(tenantLine = "true")
public interface TaskPlanCursorMapper {
    // A FOR UPDATE must always reach the database, including after writes through another mapper.
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    @Select("SELECT * FROM task_plan WHERE id=#{id} AND tenant_id=#{tenant} FOR UPDATE")
    TaskPlanEntity parent(@Param("tenant") String tenant, @Param("id") long id);

    String SCOPE = "tenant_id=#{p.tenantId} AND client_id=#{p.clientId} AND plan_id=#{p.id} AND owner_jiacn=#{p.jiacn}";
    @Select("SELECT next_at FROM task_plan_cursor WHERE " + SCOPE + " FOR UPDATE")
    Long lock(@Param("p") TaskPlanEntity plan);

    @Select("SELECT plan_id FROM task_plan_cursor WHERE tenant_id=#{tenant} AND client_id=#{client} " +
            "AND owner_jiacn=#{owner} AND next_at < #{end} ORDER BY plan_id")
    List<Long> window(@Param("tenant") String tenant, @Param("client") String client,
                      @Param("owner") String owner, @Param("end") long end);

    @Insert("INSERT INTO task_plan_cursor(tenant_id,client_id,plan_id,owner_jiacn,next_at) " +
            "VALUES(#{p.tenantId},#{p.clientId},#{p.id},#{p.jiacn},#{next})")
    int insert(@Param("p") TaskPlanEntity plan, @Param("next") long next);

    @Update("UPDATE task_plan_cursor SET next_at=#{next} WHERE " + SCOPE + " AND next_at=#{expected}")
    int advance(@Param("p") TaskPlanEntity plan,@Param("expected") long expected,@Param("next") long next);

    @Delete("DELETE FROM task_plan_cursor WHERE " + SCOPE + " AND next_at=#{expected}")
    int remove(@Param("p") TaskPlanEntity plan,@Param("expected") long expected);
}
