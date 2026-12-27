package cn.jia.agent.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Additive maintenance only. Never backfill a legacy team or silently repair drift. */
@Component
@Profile("schema-maintenance")
public final class TeamPlanSchemaInitializer implements InitializingBean {
    private final JdbcTemplate db;
    public TeamPlanSchemaInitializer(JdbcTemplate db) { this.db=db; }
    @Override public void afterPropertiesSet() throws Exception {
        var ddl=new ClassPathResource("team/team-2.sql").getContentAsString(StandardCharsets.UTF_8);
        for (String sql:ddl.split(";")) {
            sql=sql.strip();
            if (sql.isEmpty()) continue;
            String name=sql.split(" ")[5];
            check(name.matches("agent_team_[a-z_]+") && sql.startsWith("CREATE TABLE IF NOT EXISTS "));
            db.execute(sql);
            check(Integer.valueOf(1).equals(db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=? AND engine='InnoDB' AND table_collation='utf8mb4_0900_bin'",Integer.class,name)));
            for (String line:sql.substring(sql.indexOf('(')+1,sql.lastIndexOf(')')).split("\n")) {
                line=line.strip().replaceFirst(",$","");
                if (line.isEmpty()) continue;
                var parts=line.split(" ");
                if (line.contains("KEY ")) {
                    String index=parts[0].equals("PRIMARY")?"PRIMARY":parts[parts.length-2];
                    var actual=db.queryForObject("SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=? AND index_name=? AND non_unique=? AND sub_part IS NULL",
                            String.class,name,index,parts[0].equals("KEY")?1:0);
                    check(line.substring(line.indexOf('(')+1,line.length()-1).equals(actual));
                } else {
                    String type=parts[1].equals("BOOLEAN")?"tinyint(1)":parts[1].toLowerCase(Locale.ROOT);
                    String nullable=line.endsWith("NOT NULL")?"NO":"YES";
                    var row=db.queryForMap("SELECT column_type,is_nullable,collation_name,generation_expression FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name=? AND column_name=?",name,parts[0]);
                    check(type.equals(row.get("column_type")) && nullable.equals(row.get("is_nullable")));
                    if (type.contains("char") || type.contains("text")) check("utf8mb4_0900_bin".equals(row.get("collation_name")));
                    if (line.contains("GENERATED")) check(!Objects.toString(row.get("generation_expression"),"").isBlank());
                }
            }
        }
    }
    private static void check(boolean ok) { if (!ok) throw new IllegalStateException("Team schema drift"); }
}
