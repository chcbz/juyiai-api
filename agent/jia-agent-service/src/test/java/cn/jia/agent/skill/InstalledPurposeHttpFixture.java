package cn.jia.agent.skill;

import cn.jia.agent.dao.*;
import cn.jia.agent.mapper.skill.*;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.service.*;
import cn.jia.economy.mapper.*;
import cn.jia.economy.service.skill.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.List;
import static cn.jia.agent.skill.SkillManagementCodec.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Isolated recommendation read fixture: database represents a completed installation, not a simulated purchase.
 * Chat owns the real transient registry, native proof revalidation uses production SQL. No external WS: socket/subscription liveness, catalog declarations and feature availability are fixture inputs. */
public final class InstalledPurposeHttpFixture {
    private static final String HASH="a".repeat(64);
    @org.apache.ibatis.plugin.Intercepts(@org.apache.ibatis.plugin.Signature(type=org.apache.ibatis.executor.statement.StatementHandler.class,method="query",args={java.sql.Statement.class,org.apache.ibatis.session.ResultHandler.class}))
    public static final class CompletedReads implements org.apache.ibatis.plugin.Interceptor {
        private final java.util.function.Consumer<String> observed;
        public CompletedReads(java.util.function.Consumer<String> observed){this.observed=observed;}
        public Object intercept(org.apache.ibatis.plugin.Invocation invocation) throws Throwable {
            String sql=((org.apache.ibatis.executor.statement.StatementHandler)invocation.getTarget()).getBoundSql().getSql();
            Object result=invocation.proceed();
            observed.accept(sql);
            return result;
        }
    }
    private final java.util.concurrent.atomic.AtomicLong inventory=new java.util.concurrent.atomic.AtomicLong();
    public long inventoryExecutions(){return inventory.get();}
    public final SkillManagementService skills;
    private final SkillRelationshipAuthorizations relationships;
    private final JdbcTemplate db;
    private final String tenant,client,owner;
    private final AgentRuntimeAuthenticationService auth;
    private final cn.jia.chat.handler.SkillExecutionSessionRegistry catalog=new cn.jia.chat.handler.SkillExecutionSessionRegistry();
    public InstalledPurposeHttpFixture(JdbcTemplate db,PlatformTransactionManager tx,String tenant,String client,String owner,AgentRuntimeAuthenticationService auth) throws Exception {
        this.db=db;this.tenant=tenant;this.client=client;this.owner=owner;this.auth=auth;
        for(String ddl:List.of("agent-runtime-session-fence-v1","agent-runtime-v1-schema","economy-v0-skill-marketplace","economy-v0-skill-application","economy-skill-management-sm-c1"))
            new ResourceDatabasePopulator(new ClassPathResource("db/"+ddl+".sql")).execute(db.getDataSource());
        var conf=new com.baomidou.mybatisplus.core.MybatisConfiguration();conf.setMapUnderscoreToCamelCase(true);conf.addMapper(SkillManagementMapper.class);conf.addInterceptor(new CompletedReads(sql->{if(sql.contains("q.inventory_snapshot_json") && sql.contains("JOIN economy_hosting_lease"))inventory.incrementAndGet();}));
        var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();factory.setDataSource(db.getDataSource());factory.setConfiguration(conf);
        var mapper=new SqlSessionTemplate(factory.getObject()).getMapper(SkillManagementMapper.class);
        skills=reader(mapper,tx,new cn.jia.core.security.FixedTenantAdmissionPolicy(tenant,client),auth,catalog);
        relationships=new SkillRelationshipAuthorizations(mapper,true);skills.setRelationshipAuthorizations(relationships);
        publish(db,tenant,client,"合同审查","核对合同条款");
    }
    public static void publish(JdbcTemplate db,String tenant,String client,String title,String description) {
        db.update("INSERT INTO agent_skill_product(tenant_id,client_id,product_id,name,description,status,current_product_version_id,create_time,update_time) VALUES(?,?,'rec-product',?,?,'PUBLISHED','rec-version',1,1)",tenant,client,title,description);
        db.update("INSERT INTO agent_skill_product_version(tenant_id,client_id,product_version_id,product_id,version_sequence,skill_key,skill_version,price_wen,package_sha256,package_size,approved_permissions_manifest,approved_permissions_sha256,create_time) VALUES(?,?,'rec-version','rec-product',1,'rec-skill','1.0.0',0,UNHEX(?),1,'[]',UNHEX(?),1)",tenant,client,HASH,HASH);
    }
    public static SkillManagementService reader(SkillManagementMapper mapper,PlatformTransactionManager tx,
            cn.jia.core.security.FixedTenantAdmissionPolicy partition,AgentRuntimeAuthenticationService auth,
            SkillCapabilityLookup catalog) {
        return reader(mapper,tx,partition,auth,catalog,mock(SkillCatalogMapper.class),mock(SkillInstallationMapper.class),
                mock(SkillTradeService.class),mock(PublishedCapabilityQuoteSpecs.class));
    }
    public static SkillManagementService reader(SkillManagementMapper mapper,PlatformTransactionManager tx,
            cn.jia.core.security.FixedTenantAdmissionPolicy partition,AgentRuntimeAuthenticationService auth,
            SkillCapabilityLookup catalog,SkillCatalogMapper market,SkillInstallationMapper installations,
            SkillTradeService trade,PublishedCapabilityQuoteSpecs specs) {
        var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();beans.registerSingleton("catalog",catalog);
        return new SkillManagementService(mapper,market,installations,mock(SkillMarketplaceService.class),trade,
                mock(SkillAgentVersions.class),mock(AgentRuntimeDao.class),mock(AgentRuntimeV1InstallationDao.class),auth,
                mock(AgentIdentityService.class),beans.getBeanProvider(SkillPackages.class),beans.getBeanProvider(SkillInstallCommandWriter.class),
                beans.getBeanProvider(AgentManagedSessionLookup.class),beans.getBeanProvider(SkillCapabilityLookup.class),tx,
                mock(cn.jia.agent.hosting.HostingRentWorkAdmission.class),specs,partition);
    }
    private static java.util.Map<String,Object> instruction(String agent) {
        return map("skillInstallationId","si_"+agent,"productVersionId","rec-version","skillVersion","1.0.0",
                "packageSha256",HASH,"manifestSha256",null,"byteLength","1","kind","INSTRUCTION");
    }
    public static void authorize(JdbcTemplate db,String tenant,String client,String agent,String rt,String host) {
        authorize(db,tenant,client,agent,rt,host,json(instruction(agent)));
    }
    private static void authorize(JdbcTemplate db,String tenant,String client,String agent,String rt,String host,String pkg) {
        String install="si_"+agent;
        db.update("INSERT INTO agent_skill_managed_state(tenant_id,client_id,agent_id,skill_key,skill_revision,active_installation_id,active_policy_revision,desired_enabled,admission_enabled) VALUES(?,?,?,'rec-skill',1,?,1,TRUE,FALSE)",tenant,client,agent,install);
        db.update("INSERT INTO agent_skill_installation_authorization(tenant_id,client_id,installation_id,change_id,entitlement_id,package_json,details_json,permissions_json,permissions_sha256,runtime_installation_id,runtime_host_id) VALUES(?,?,?,?,?,?,'{}','[]',?,?,?)",tenant,client,install,"change_"+agent,"ent_"+agent,pkg,hash("cyf.skill.permissions.v1",List.of()),rt,host);
    }
    /** Synthetic completed free installation for the real catalog, trade, binding and evidence readers.
     * This does not enable the install command channel or execute a purchase. */
    public static void completed(JdbcTemplate db,String tenant,String client,String owner,String agent,String rt,String host,
                                 PublishedCapabilityQuoteSpecs specs) {
        String install="si_"+agent,change="change_"+agent,entitlement="ent_"+agent,order="order_"+agent,quote="quote_"+agent;
        var pkg=instruction(agent);
        pkg.put("quoteSpecBindings",specs.bindingsForVersion(tenant,client,"rec-version"));
        var dto=map("skillChangeId",change,"agentId",agent,"skillKey","rec-skill","action","INSTALL","skillRevision","1",
                "changeRevision","1","attempt",1,"source",null,"target",pkg,"status","SUCCEEDED","desiredEnabled",true,
                "runtimeSynced",true,"reasonCode",null,"retryAllowed",false,"orderId",order,"fundingStatus","CAPTURED",
                "price",map("amountMinor","0","currency","WEN"),"actorLabel","test","createdAt",1,"updatedAt",2);
        var evidence=map("observedCommandId","command","phase","ACTIVATE","outcome","APPLIED","actual",pkg,
                "appliedRevision","1","preparedSha256",null,"readiness","NOT_EXECUTABLE","reasonCode",null,"observedAt",2);
        validate("SkillChange",dto);validate("InstallEvidence",evidence);
        db.update("""
                INSERT INTO economy_skill_purchase_quote(quote_id,actor_type,actor_id,idempotency_key,request_hash,product_version_id,target_agent_id,
                  expected_agent_version,expected_price_wen,approved_permissions_manifest,approved_permissions_sha256,deployment_restriction,expires_at,tenant_id,client_id,create_time)
                VALUES(?,'USER',?,?,UNHEX(?),'rec-version',?,1,0,'[]',UNHEX(?),'NONE',10,?,?,1)
                """,quote,owner,java.util.UUID.randomUUID().toString(),HASH,agent,HASH,tenant,client);
        db.update("""
                INSERT INTO economy_skill_order(order_id,quote_id,product_version_id,target_agent_id,buyer_type,buyer_id,seller_type,seller_id,
                  price_wen,expected_agent_version,permission_grant_version,approved_permissions_manifest,approved_permissions_sha256,status,tenant_id,client_id,held_at,active_at,update_time)
                VALUES(?,?,'rec-version',?,'USER',?,'SYSTEM','SKILL_STORE',0,1,1,'[]',UNHEX(?),'ACTIVE',?,?,1,2,2)
                """,order,quote,agent,owner,HASH,tenant,client);
        db.update("""
                INSERT INTO agent_skill_installation(installation_id,order_id,product_version_id,target_agent_id,message_id,request_id,command_id,
                  attempt,fencing_token,delivery_epoch,skill_key,skill_version,package_size,package_sha256,download_path,status,tenant_id,client_id,create_time,installed_at,update_time)
                VALUES(?,?,'rec-version',?,'message','request','command',1,1,1,'rec-skill','1.0.0',1,UNHEX(?),'/fixture','SUCCEEDED',?,?,1,2,2)
                """,install,order,agent,HASH,tenant,client);
        db.update("""
                INSERT INTO agent_skill_entitlement(entitlement_id,order_id,installation_id,product_version_id,target_agent_id,skill_key,skill_version,
                  permission_grant_version,approved_permissions_manifest,approved_permissions_sha256,status,tenant_id,client_id,create_time,activated_at,update_time)
                VALUES(?,?,?,'rec-version',?,'rec-skill','1.0.0',1,'[]',UNHEX(?),'ACTIVE',?,?,1,2,2)
                """,entitlement,order,install,agent,HASH,tenant,client);
        db.update("""
                INSERT INTO agent_skill_delivery_binding(tenant_id,client_id,installation_id,canonical_agent_id,runtime_installation_id,runtime_host_id)
                VALUES(?,?,?,?,?,?)
                """,tenant,client,install,agent,rt,host);
        db.update("""
                INSERT INTO agent_skill_change(tenant_id,client_id,change_id,agent_id,skill_key,actor_id,owner_jiacn,version,dto_json,
                  permissions_json,runtime_installation_id,runtime_host_id,entitlement_id,command_id,created_at,updated_at)
                VALUES(?,?,?,?,'rec-skill',?,?,1,?,'[]',?,?,?,'command',1,2)
                """,tenant,client,change,agent,owner,owner,json(dto),rt,host,entitlement);
        db.update("""
                INSERT INTO agent_skill_change_command(tenant_id,client_id,command_id,change_id,request_id,message_id,data_json,state,evidence_json)
                VALUES(?,?,'command',?,'request','message','{}','RESULT',?)
                """,tenant,client,change,json(evidence));
        authorize(db,tenant,client,agent,rt,host,json(pkg));
    }
    public void installed(String agent) {
        String rt="rt_"+agent;
        authorize(db,tenant,client,agent,rt,"host");
        assertEquals(1,db.update("UPDATE agent_runtime SET status='online',runtime_installation_id=?,runtime_host_id='host',runtime_instance_id='instance',runtime_session_generation=1 WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=?",rt,tenant,client,owner,agent));
        db.update("INSERT INTO agent_runtime_v1_installation(installation_id,canonical_agent_id,manifest_version,manifest_sha256,enrollment_secret_hash,enrollment_expires_at,status,tenant_id,client_id) VALUES(?,?,'test',?,UNHEX(?),1,'ACTIVE',?,?)",rt,agent,HASH,HASH,tenant,client);
        assertEquals(1,db.update("UPDATE agent_runtime SET token_hash=? WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=?","urs1:"+HASH+":1:1",tenant,client,owner,agent));
        registerSession(agent,1L);
    }
    public void registerSession(String agent,long generation){
        String rt="rt_"+agent;
        var proof=new AgentRuntimeAuthenticationService.Proof(new AgentRuntimeAuthentication.Scope(tenant,client,owner,agent,"instance"),rt,"host",generation,HASH,1L,1L);
        String socket="fixture-session-"+generation+agent;
        register(catalog,auth,socket,auth.bind(socket,proof,()->true));
    }
    public static void register(cn.jia.chat.handler.SkillExecutionSessionRegistry catalog,AgentRuntimeAuthenticationService auth,
                                String socket,AgentRuntimeAuthenticationService.Receipt receipt) {
        var fact=new SkillCapabilityLookup.RuntimeSkill("rec-skill","1.0.0",HASH,null,null,
                SkillCapabilityLookup.Readiness.NOT_EXECUTABLE,null,null,null,"si_"+receipt.agentId(),"rec-version","INSTRUCTION","1",true,1L);
        register(catalog,auth,socket,receipt,new SkillCapabilityLookup.Catalog("1",List.of(fact)));
    }
    public static void register(cn.jia.chat.handler.SkillExecutionSessionRegistry catalog,AgentRuntimeAuthenticationService auth,
                                String socket,AgentRuntimeAuthenticationService.Receipt receipt,SkillCapabilityLookup.Catalog declaration) {
        String tenant=receipt.tenantId(),client=receipt.clientId(),owner=receipt.ownerJiacn(),agent=receipt.agentId();
        String instance=receipt.runtimeInstanceId();
        var fence=new AgentManagedSessionLookup.SessionFence(receipt.installationId(),receipt.hostId(),instance,receipt.sessionGeneration());
        catalog.registerObserved(socket,new SkillCapabilityLookup.Scope(tenant,client,owner,agent),fence,declaration,
                ()->auth.isCurrentBinding(socket,tenant,client,owner,agent,instance),
                observation->observation instanceof AgentRuntimeAuthenticationService.RecommendationChannel channel && channel.issued(receipt)
                        && channel.matches(socket,tenant,client,owner,agent,instance));
    }
    /** Synthetic settled rows exercise the read contract only; no money operations or historical pricing samples. */
    public void retained(String agent) throws Exception {
        String lease="lease_"+agent,intent="intent_"+agent,quote="quote_"+agent,install="si_"+agent;
        var ref=new cn.jia.agent.hosting.ManagedHostingProvisioner.ManagedSkillReference(install,"rec-version","1.0.0","INSTRUCTION",HASH,null);
        String json=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(List.of(new cn.jia.agent.hosting.ManagedHostingProvisioner.InstalledSkill("rec-skill","MANAGED",HASH,true,ref)));
        long binding=db.queryForObject("SELECT binding_id FROM agent_runtime WHERE tenant_id=? AND client_id=? AND agent_id=?",Long.class,tenant,client,agent);
        db.update("INSERT INTO economy_hosting_rent_quote(quote_id,quote_purpose,plan_id,plan_version,amount_wen,recurring_amount_wen,initial_skill_count,inventory_snapshot_json,period_seconds,principal_type,principal_id,persona_code,agent_id,idempotency_key,request_hash,expires_at,tenant_id,client_id,create_time) VALUES(?,'INITIAL','fixture',1,1,1,1,?,1,'USER','fixture-user','fixture',?,'retained-key',UNHEX(?),2,?,?,1)",quote,json,agent,HASH,tenant,client);
        db.update("INSERT INTO economy_hosting_lease(lease_id,principal_type,principal_id,persona_code,agent_id,binding_id,plan_id,plan_version,amount_wen,period_seconds,status,latest_intent_id,version,tenant_id,client_id,create_time,update_time) VALUES(?,'USER','fixture-user','fixture',?,?,'fixture',1,1,1,'ACTIVE',?,1,?,?,1,1)",lease,agent,Long.toString(binding),intent,tenant,client);
        db.update("INSERT INTO economy_hosting_provisioning_intent(intent_id,lease_id,quote_id,quote_purpose,principal_type,principal_id,persona_code,agent_id,amount_wen,period_seconds,status,settlement_kind,capture_transaction_id,escrow_version,version,tenant_id,client_id,create_time,update_time) VALUES(?,?,?,'INITIAL','USER','fixture-user','fixture',?,1,1,'ACTIVE','PAID',NULL,1,1,?,?,1,1)",intent,lease,quote,agent,tenant,client);
        assertEquals(1,db.update("UPDATE agent_skill_installation_authorization SET runtime_host_id='previous-host' WHERE tenant_id=? AND client_id=? AND installation_id=?",tenant,client,install));
        var right=new SkillManagementMapper.InventoryKey(agent,owner);var other=new SkillManagementMapper.InventoryKey("other",owner);
        assertTrue(relationships.readMany(tenant,client,List.of(right,other)).isEmpty());
        assertEquals(1,db.update("UPDATE economy_hosting_provisioning_intent SET capture_transaction_id='synthetic-capture' WHERE tenant_id=? AND client_id=? AND intent_id=? AND capture_transaction_id IS NULL",tenant,client,intent));
        assertEquals(java.util.Set.of(right),relationships.readMany(tenant,client,List.of(right,other)).keySet());
        assertTrue(relationships.readMany(tenant,client,List.of(new SkillManagementMapper.InventoryKey(agent,owner+"-other"),other)).isEmpty());
    }
    public void withdraw(){withdraw(db,tenant,client);}
    public static void withdraw(JdbcTemplate db,String tenant,String client){assertEquals(1,db.update("UPDATE agent_skill_product SET status='RETIRED',version=version+1 WHERE tenant_id=? AND client_id=? AND product_id='rec-product' AND status='PUBLISHED'",tenant,client));}
}
