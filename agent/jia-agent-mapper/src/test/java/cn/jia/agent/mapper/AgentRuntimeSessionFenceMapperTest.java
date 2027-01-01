package cn.jia.agent.mapper;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeSessionFenceMapperTest {
    @Test void readAndLockAreByteExactForEverySubjectCoordinate() throws Exception {
        for (String method : java.util.List.of("findInScope", "lockInScope")) {
            String sql = String.join("\n", AgentRuntimeMapper.class.getMethod(method, String.class, String.class, String.class)
                    .getAnnotation(Select.class).value());
            for (var coordinate : java.util.Map.of("tenant_id", "tenantId", "client_id", "clientId", "agent_id", "agentId").entrySet()) {
                assertTrue(sql.contains("CAST(" + coordinate.getKey() + " AS BINARY) = CAST(#{" + coordinate.getValue() + "} AS BINARY)"));
                assertTrue(sql.contains("OCTET_LENGTH(" + coordinate.getKey() + ") = OCTET_LENGTH(#{" + coordinate.getValue() + "})"));
            }
            assertEquals(method.equals("lockInScope"), sql.contains("FOR UPDATE"));
        }
    }
    @Test void boundDisplayDoesNotLoadPrivateRuntimeData() throws Exception {
        var query = AgentRuntimeMapper.class.getMethod("findBoundDisplay", String.class, String.class,
                String.class, String.class, long.class).getAnnotation(Select.class);
        String sql = String.join(" ", query.value()).replaceAll("\\s+", " ").strip();
        assertTrue(sql.startsWith("SELECT name, status FROM agent_runtime WHERE "), sql);
        assertTrue(sql.contains("binding_id = #{bindingId}"));
        assertTrue(sql.contains("CAST(owner_jiacn AS BINARY) = CAST(#{ownerJiacn} AS BINARY)"));
        assertTrue(sql.contains("OCTET_LENGTH(owner_jiacn) = OCTET_LENGTH(#{ownerJiacn})"));
    }
}
