package cn.jia.task.scheduling;

import cn.jia.task.mapper.ScheduledWorkMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ScheduledLaneQueryTest {
    @Test void combinedDeadlinesAgreeWithIndividualLanesAndPartitionBeforeAggregation() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:lanes;MODE=MySQL","sa","");
        try(var connection=ds.getConnection()) {
            var jdbc=new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE task_scheduled_work(tenant_id VARCHAR,client_id VARCHAR,target_node VARCHAR,handler VARCHAR,next_wake_at BIGINT)");
            var config=new org.apache.ibatis.session.Configuration();
            config.addMapper(ScheduledWorkMapper.class);
            var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);
            var mapper=new SqlSessionTemplate(factory.getObject()).getMapper(ScheduledWorkMapper.class);
            var controls=Set.of("first","second");
            jdbc.update("INSERT INTO task_scheduled_work VALUES('t','c','node','normal',0),('t','c','node','first',NULL),('t','other','node','second',0),('foreign','c','node','first',0),('t','c','other','first',0)");
            assertEquals(new ScheduledWorkMapper.LaneDelays(null,0L),mapper.laneDelays("t","c","node",controls));
            assertEquals(new ScheduledWorkMapper.LaneDelays(0L,0L),mapper.laneDelays("t",null,"node",controls));
            jdbc.update("INSERT INTO task_scheduled_work VALUES('t','c','node','second',?)",System.currentTimeMillis()+60000);
            var future=mapper.laneDelays("t","c","node",controls);
            assertTrue(future.control()>0);assertEquals(0L,future.general());
        }
    }
}
