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

    @Test void authenticatedWaitReturnsOnlyAnEmptyHintAfterCommitAndRequiresFreshExchange() throws Exception {
        var store = mock(HostingOutboundStore.class);
        var grant = new HostingOutboundStore.Grant("t","c","a","h","o","agent","CONTROL","ACTIVE");
        when(store.idleGrant(eq("t"),eq("c"),any(),eq("h"),eq("a"))).thenReturn(grant);
        when(store.lock("t","c","a")).thenReturn(grant);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                new DriverManagerDataSource("jdbc:h2:mem:signal","sa",""));
        var tx = new org.springframework.transaction.support.TransactionTemplate(manager);
        var service = new HostingOutboundExchangeService(store, mock(HostingHostStore.class),
                new FixedTenantAdmissionPolicy("t","c"),manager);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new cn.jia.agent.api.HostingOutboundController(service))
                .setControllerAdvice(new cn.jia.core.config.ApiEnvelopeAdvice(), new cn.jia.core.config.ApiRequestEnvelopeAdvice())
                .addFilters(new cn.jia.core.filter.RequestIdFilter(), new cn.jia.agent.security.HostingOutboundCredentialFilter()).build();
        var post = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(HostingOutboundExchangeService.PATH)
                .header("Authorization", "RuntimeHosting rth1_"+"a".repeat(64)).header("X-Request-Id","req")
                .contentType("application/json").content("""
                {"protocolVersion":1,"requestId":"req","data":{"hostId":"h","authorizationId":"a","runtimeInstanceId":"r","result":null}}
                """);
        var legacy = mvc.perform(post).andReturn();
        assertEquals(200, legacy.getResponse().getStatus());
        assertTrue(cn.jia.core.audit.AccessLogContext.skipRequested(legacy.getRequest()));
        assertFalse(legacy.getRequest().isAsyncStarted());
        assertNull(legacy.getResponse().getHeader("Preference-Applied"));
        var pending = mvc.perform(post.header("Prefer","wait=15")).andReturn();
        assertTrue(cn.jia.core.audit.AccessLogContext.skipRequested(pending.getRequest()));
        assertTrue(pending.getRequest().isAsyncStarted());
        assertEquals(15000L, pending.getRequest().getAsyncContext().getTimeout());
        var signals = service.wakeups();
        long before = signals.snapshot();
        tx.executeWithoutResult(status -> { signals.afterCommit(grant); status.setRollbackOnly(); });
        assertEquals(before, signals.snapshot());
        var other = new HostingOutboundStore.Grant("t","other","a","h","o","agent","CONTROL","ACTIVE");
        tx.executeWithoutResult(status -> signals.afterCommit(other));
        assertThrows(IllegalStateException.class, () -> pending.getAsyncResult(0));
        tx.executeWithoutResult(status -> {
            service.enqueue("t","c","a",Map.of("protocolVersion",1,"requestId","req","messageType","hosting.inventory",
                    "messageId","inventory-1","data",Map.of("tenantId","t","clientId","c","ownerJiacn","o","canonicalAgentId","agent")),1);
            assertThrows(IllegalStateException.class, () -> pending.getAsyncResult(0));
        });
        var reply = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(pending))
                .andReturn().getResponse();
        assertEquals(200, reply.getStatus());
        assertEquals("wait=15", reply.getHeader("Preference-Applied"));
        assertEquals("req", reply.getHeader("X-Request-Id"));
        var data = (Map<?,?>)HostingOutboundExchangeService.parse(reply.getContentAsString()).get("data");
        assertTrue(data.containsKey("command")); assertNull(data.get("command"));
        verify(store, times(2)).idleGrant(eq("t"),eq("c"),any(),eq("h"),eq("a"));
        var raced = new java.util.concurrent.atomic.AtomicBoolean();
        signals.subscribe(before,grant,() -> raced.set(true)); assertTrue(raced.get());
        var cancel = signals.subscribe(signals.snapshot(),grant,() -> {});
        assertNotNull(cancel); assertNull(signals.subscribe(signals.snapshot(),grant,() -> {}));
        cancel.run(); assertNotNull(signals.subscribe(signals.snapshot(),grant,() -> {}));
    }
}
