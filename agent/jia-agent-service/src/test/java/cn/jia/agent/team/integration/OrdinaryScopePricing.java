package cn.jia.agent.team.integration;

import cn.jia.agent.mapper.skill.CapabilityQuoteSpecMapper;
import cn.jia.agent.requirement.ConfirmedScope;
import cn.jia.agent.security.RegisteredPricingProfiles;
import cn.jia.agent.service.AgentManagedSessionLookup.SessionFence;
import cn.jia.agent.skill.*;
import cn.jia.agent.skill.quote.*;
import cn.jia.economy.mapper.*;
import cn.jia.economy.pricing.*;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.service.impl.DatabaseCostRouteBindings;
import cn.jia.economy.service.impl.DatabaseScopedGroupPolicies;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated upstream facts, not payment or a calibration result. The ordinary quote reader must
 * resolve the actual registration, cost route, approved policy and published revision from MySQL. */
final class OrdinaryScopePricing {
    private static final String H="a".repeat(64);
    private final JdbcTemplate db;
    private final EconomyScope scope;
    private final CapabilityQuoteSpecMapper declarations;
    final RegisteredPricingProfiles profiles;
    final PublishedCapabilityQuoteSpecs specs;
    final DatabaseCostRouteBindings routes;
    final DatabaseScopedGroupPolicies policies;
    private final ObjectMapper json=new ObjectMapper();
    final CapabilityQuoteSpec spec=new CapabilityQuoteSpec(CapabilityQuoteSpec.SCHEMA,"notice.check","1",Map.of(),
            List.of(new CapabilityQuoteSpec.CostDimension("count",CapabilityQuoteSpec.Source.INPUT_COUNT,null,
                    ConfirmedScope.ValueType.INTEGER,"unit/items",null,Set.of())),
            List.of(new CapabilityQuoteSpec.Bucket("inline",Map.of("count",new CapabilityQuoteSpec.Range("0","1",Set.of()))),
                    new CapabilityQuoteSpec.Bucket("pair",Map.of("count",new CapabilityQuoteSpec.Range("2","3",Set.of())))));
    private final CostRouteReference reference=new CostRouteReference("MODEL_RESPONSE","INFERENCE","provider","model","TOKENS_V1");
    private final CostPricingRoute.TokenRoute route=new CostPricingRoute.TokenRoute("channel","model","tier","TOKENS_V1");
    private CostProfile profile;
    private SessionFence fence;

    static void schema(DataSource source) {
        new ResourceDatabasePopulator(new ClassPathResource("db/economy-group-budget-v1.sql"),
                new ClassPathResource("db/economy-cost-route-binding.sql")).execute(source);
        var triggers=new ResourceDatabasePopulator(new ClassPathResource("db/economy-group-budget-approval-v1.sql"),
                new ClassPathResource("db/economy-group-study-v1.sql"));
        triggers.setSeparator("$$");triggers.execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/economy-group-study-scope-v1.sql")).execute(source);
    }
    OrdinaryScopePricing(JdbcTemplate db,SqlSessionTemplate sql,String tenant,String client,
                         PublishedCapabilityQuoteSpecs specs,SkillManagementService installations) {
        this.db=db;scope=new EconomyScope(tenant,client);
        declarations=sql.getMapper(CapabilityQuoteSpecMapper.class);
        this.specs=specs;
        profiles=new RegisteredPricingProfiles(db,installations);
        routes=new DatabaseCostRouteBindings(sql.getMapper(CostRouteBindingMapper.class),json);
        policies=new DatabaseScopedGroupPolicies(sql.getMapper(ScopedGroupPolicyMapper.class));
    }
    void install(TransactionTemplate tx,String provider,String agent) {
        String tenant=scope.tenantId(),client=scope.clientId();
        InstalledPurposeHttpFixture.publish(db,tenant,client,"通知核对","对照两份通知，列出变更事项");
        assertEquals(1,declarations.insertSpec(tenant,client,spec.capabilityId(),"1",spec.specSha(),CapabilityQuoteSpecJson.write(spec)));
        assertEquals(1,declarations.insertBinding(tenant,client,"rec-version",spec.capabilityId(),"1",spec.specSha()));
        readFence(provider,agent);
        InstalledPurposeHttpFixture.completed(db,tenant,client,provider,agent,fence.runtimeInstallationId(),fence.hostId(),specs);
        observe(tx,provider,agent,"rec-skill","1.0.0",H,"si_"+agent);
    }
    // Only the test tariff route is supplied here. Never overwrite the Runtime's measured report.
    void bindInstalledRoute(TransactionTemplate tx,MeasuredCostProfile measured) {
        assertEquals(1,measured.routeRefs().size());var ref=measured.routeRefs().getFirst();
        assertEquals("MODEL_RESPONSE",ref.kind());assertEquals("INFERENCE",ref.component());
        assertEquals("fixture-model",ref.modelOrTool());assertEquals("RESPONSES_TEXT_TOKENS_V1",ref.normalizationBasis());
        var tariff=new CostPricingRoute.TokenRoute("channel",ref.modelOrTool(),"tier",ref.normalizationBasis());
        profile=new CostProfile(measured,List.of(new CostProfile.Route(ref,tariff)));
        tx.executeWithoutResult(status->routes.publish(scope,ref,0,tariff));
    }
    private void readFence(String provider,String agent) {
        fence=db.queryForObject("""
                SELECT runtime_installation_id,runtime_host_id,runtime_instance_id,runtime_session_generation
                FROM agent_runtime WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=?
                """,(r,i)->new SessionFence(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),scope.tenantId(),scope.clientId(),provider,agent);
    }
    private void observe(TransactionTemplate tx,String provider,String agent,String key,String version,String digest,String installation) {
        String tenant=scope.tenantId(),client=scope.clientId();
        var slot=new MeasuredCostProfile.Slot(0,spec.capabilityId(),spec.version(),spec.specSha(),List.of(),key,version,digest,installation);
        var measurement=new MeasuredCostProfile("plan",1,0,List.of(slot),"native-1","ctx",H,H,"capture-1",List.of(reference));
        profile=new CostProfile(measurement,List.of(new CostProfile.Route(reference,route)));
        tx.executeWithoutResult(status->{
            profiles.observe(tenant,client,provider,agent,fence,new CostProfileReport(1,List.of(measurement)).wire());
            routes.publish(scope,reference,0,route);
        });
    }
    private static ConfirmedScope twoItems(List<String> dependencies) {
        var items=List.of(new ConfirmedScope.WorkItem("first","notice.check","1",Map.of(),Map.of(),List.of(),List.of()),
                new ConfirmedScope.WorkItem("next","notice.check","1",Map.of(),Map.of(),List.of(),dependencies));
        var payload=new ConfirmedScope.Payload(ConfirmedScope.VERSION,items,"both");
        return new ConfirmedScope(2,payload.requirementDigest("test","",H),payload.digest(H),H,ConfirmedScope.VERSION,1,items,"both");
    }
    // Independent coverage probes on the same installed skill, not edits to the buyer's single-item order.
    void verifyCompositeThenWithdrawPricing(TransactionTemplate tx,String provider,String agent,long binding) {
        String tenant=scope.tenantId(),client=scope.clientId();
        var target=new cn.jia.agent.service.TaskAssigneeAuthorityService.Target(tenant,client,provider,agent,binding,1L);
        var pair=twoItems(List.of("first"));
        tx.executeWithoutResult(status->assertFalse(profiles.coversAtAssignment(target,pair)));
        var slots=List.of(new MeasuredCostProfile.Slot(0,spec.capabilityId(),"1",spec.specSha(),List.of(),"rec-skill","1.0.0",H,"si_"+agent),
                new MeasuredCostProfile.Slot(1,spec.capabilityId(),"1",spec.specSha(),List.of(0),"rec-skill","1.0.0",H,"si_"+agent));
        var combined=new MeasuredCostProfile("pair",1,0,slots,"native-1","ctx",H,H,"capture-1",List.of(reference));
        tx.executeWithoutResult(status->profiles.observe(tenant,client,provider,agent,fence,new CostProfileReport(2,List.of(combined)).wire()));
        tx.executeWithoutResult(status->{
            assertTrue(profiles.coversAtAssignment(target,pair));
            assertFalse(profiles.coversAtAssignment(target,twoItems(List.of())));
            assertFalse(profiles.coversAtAssignment(new cn.jia.agent.service.TaskAssigneeAuthorityService.Target(
                    tenant,client,provider,agent,binding+1,1L),pair));
        });
        tx.executeWithoutResult(status->{
            profiles.observe(tenant,client,provider,agent,fence,null);
            assertEquals(1,declarations.withdraw(tenant,client,spec.capabilityId(),"1",spec.specSha()));
        });
        tx.executeWithoutResult(status->{
            assertFalse(profiles.coversAtAssignment(target,pair));
            assertTrue(specs.lockBindingsForVersions(tenant,client,List.of("rec-version")).get("rec-version").isEmpty());
        });
    }
    void publishBaseline(TransactionTemplate tx,String bucket,java.math.BigDecimal totalYuan) {
        var shape=List.of(new GroupMeanPricing.ScopeSlot(0,spec.capabilityId(),"1",spec.specSha(),List.of()));
        var input=new GroupMeanPricing.ScopeInput(shape,List.of(bucket),profile.configSemanticSha());
        var policy=new GroupMeanPricing.ScopedPolicy("scope-1",input.specShas(),input.scopeShapeSha(),"config-1",
                GroupMeanPricing.ScopedPolicy.definitionsSha(input.specShas()),3);
        var group=new GroupMeanPricing.ScopeGroup(policy.featureVersion(),policy.sha(),shape,input.bucketIds(),profile.compatibleConfiguration());
        String t=scope.tenantId(),c=scope.clientId();
        var receipt=new LinkedHashMap<String,Object>();
        receipt.putAll(Map.of("purpose","SCOPED_GROUP_HOLDOUT_RELEASE_V1","tenant",t,"client",c,"approvalRef","isolated-synthetic",
                "protocolSha",H,"evaluationSha","b".repeat(64),"policy",policy,"policySha",policy.sha(),"inputSha",input.key(),"groupSha",group.key()));
        receipt.putAll(Map.of("scopeShape",shape,"bucketIds",input.bucketIds(),"compatibleConfig",profile.compatibleConfiguration(),
                "holdoutCases",3,"estimatedCases",3,"actualSum",1,"absoluteErrorSum",0,"positiveCostP90RelativeError",0));
        String raw=json.writeValueAsString(receipt);
        String sha=db.queryForObject("SELECT SHA2(?,256)",String.class,raw);
        tx.executeWithoutResult(status->{
            db.update("INSERT INTO economy_budget_publish_approval(approval_sha,authority_json) VALUES(?,?)",sha,raw);
            policies.select(scope,input,sha,null);
            db.update("""
                    INSERT INTO economy_budget_group_head(tenant_id,client_id,group_sha,generation,status,active_revision,book_epoch,tariff_sha,attempt,policy_sha,updated_at)
                    VALUES(?,?,?,1,'ACTIVE',1,1,?,0,?,CURRENT_TIMESTAMP(3))
                    """,t,c,group.key(),H,policy.sha());
            db.update("INSERT INTO economy_budget_group_revision VALUES(?,?,?,1,1,?,?,3,?,?,CURRENT_TIMESTAMP(3))",t,c,group.key(),H,policy.sha(),totalYuan,H);
        });
    }
}
