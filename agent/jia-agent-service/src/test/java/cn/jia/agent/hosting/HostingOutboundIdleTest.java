package cn.jia.agent.hosting;

import cn.jia.agent.mapper.hosting.HostingHostStore;
import cn.jia.agent.mapper.hosting.HostingOutboundStore;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostingOutboundIdleTest {
    @Test void onlyAnAuthenticatedEmptyQueueCanAvoidTheLockedExchange() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:idle;MODE=MySQL","sa","");
        try(var connection=ds.getConnection()) {
            var db=new JdbcTemplate(ds);
            db.execute("CREATE TABLE agent_hosting_host(tenant_id VARCHAR,client_id VARCHAR,host_id VARCHAR,token_hash BINARY(32),status VARCHAR)");
            db.execute("CREATE TABLE agent_hosting_authorization(tenant_id VARCHAR,client_id VARCHAR,host_id VARCHAR,authorization_id VARCHAR,owner_jiacn VARCHAR,canonical_agent_id VARCHAR,purpose VARCHAR,status VARCHAR)");
            db.execute("CREATE TABLE agent_hosting_exchange(tenant_id VARCHAR,client_id VARCHAR,authorization_id VARCHAR,completed_at BIGINT)");
            var store=new HostingOutboundStore(db);
            String token="rth1_"+"a".repeat(64);
            var hash=HostingOutboundExchangeService.tokenHash(token);
            db.update("INSERT INTO agent_hosting_host VALUES('t','c','h',?,'ACTIVE')",hash);
            db.update("INSERT INTO agent_hosting_authorization VALUES('t','c','h','a','o','agent','CONTROL','ACTIVE')");
            db.update("INSERT INTO agent_hosting_exchange VALUES('other','c','a',NULL),('t','other','a',NULL),('t','c','a',1)");
            var tx=mock(PlatformTransactionManager.class);
            var hosts=mock(HostingHostStore.class);
            var service=new HostingOutboundExchangeService(store,hosts,new FixedTenantAdmissionPolicy("t",null),tx);
            assertEquals(new HostingOutboundExchangeService.Reply("a","h",null,null),service.exchange(token,
                    new HostingOutboundExchangeService.Request("a","h","r",null),1));
            verifyNoInteractions(tx,hosts);
            assertNull(store.idleGrant("t","other",hash,"h","a"));
            assertNull(store.idleGrant("t","c",hash,"other","a"));
            assertNull(store.idleGrant("t","c",new byte[32],"h","a"));
            db.update("UPDATE agent_hosting_authorization SET status='REVOKED'");
            assertNull(store.idleGrant("t","c",hash,"h","a"));
            db.update("UPDATE agent_hosting_authorization SET status='ACTIVE'");
            db.update("UPDATE agent_hosting_host SET status='REVOKED'");
            assertNull(store.idleGrant("t","c",hash,"h","a"));
            db.update("UPDATE agent_hosting_host SET status='ACTIVE'");
            db.update("INSERT INTO agent_hosting_exchange VALUES('t','c','a',NULL)");
            assertNull(store.idleGrant("t","c",hash,"h","a"));
            assertThrows(HostingRentApplicationException.class,()->service.exchange(token,
                    new HostingOutboundExchangeService.Request("a","h","r",null),1));
            verify(tx).getTransaction(any());
            db.update("DELETE FROM agent_hosting_exchange");
            assertThrows(HostingRentApplicationException.class,()->service.exchange(token,
                    new HostingOutboundExchangeService.Request("a","h","r",Map.of()),1));
            verify(tx,times(2)).getTransaction(any());
        }
    }
}
