package cn.jia.agent.team.core;

import cn.jia.agent.team.TeamJson;
import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.config.TeamPlanSchemaInitializer;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentIdentityRegistryEntity;
import cn.jia.agent.service.AgentHostingWorkAdmission;
import cn.jia.agent.service.AgentIdentityService;
import cn.jia.agent.service.AgentTaskExecutionGrantService.Scope;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.TeamState.Executor;
import cn.jia.economy.task.TeamEarnings;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TeamOfferPublication;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Private database, local transaction probe for MONEY. No policy switch, wallet or runtime. */
class TeamSupplyMySqlTest extends SkillManagementMySqlFixture {
    private static final String AGENT="agt_"+"a".repeat(32), APPROVAL="notice_base", ROUTE="b".repeat(64);
    private static final String KEY="supply-request-001", NEXT="supply-request-002", CONFIG="cyf.team.supply.approvals";
    private static final String TENANT="t22grey";
    private static final Scope OWNER=new Scope(TENANT,"client","owner");
    private static final Executor ACTOR=new Executor(TENANT,"client","owner",AGENT,7);
    private final AgentIdentityService identities=mock(AgentIdentityService.class);
    private final AgentHostingWorkAdmission hosting=mock(AgentHostingWorkAdmission.class);
    private final TeamSupplyService.Evidence evidence=mock(TeamSupplyService.Evidence.class);
    private final Map<String,Object> approval=new LinkedHashMap<>();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private MockEnvironment env;
    private TeamSupplyService supply;
    private final TeamEarnings earnings=mock(TeamEarnings.class);
    private boolean badAppend;
    private int versionReads,rateReads;

    @BeforeEach void setup() throws Exception {
        String schema="supply_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source(schema);
        db=new JdbcTemplate(ds) {
            @Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args) {
                var rows=super.query(sql,mapper,args);
                if (sql.contains("FROM economy_team_offer")) versionReads++;
                return rows;
            }
            @Override public <T> List<T> queryForList(String sql,Class<T> type,Object... args) {
                var rows=super.queryForList(sql,type,args);
                if (sql.contains("FROM economy_team_fee")) rateReads++;
                return rows;
            }
        };
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        new TeamPlanSchemaInitializer(db).afterPropertiesSet();
        db.execute("CREATE TABLE economy_team_fee(tenant_id VARCHAR(50),client_id VARCHAR(50),fee_revision VARCHAR(100),fee_bps INT)");
        db.update("INSERT INTO economy_team_fee VALUES (?,'client','fee1',500)",TENANT);
        db.execute("CREATE TABLE economy_team_offer(tenant_id VARCHAR(50),client_id VARCHAR(50),offer_id VARCHAR(100),"
                +"template_id VARCHAR(100),slot_id VARCHAR(100),agent_id VARCHAR(100),owner_jiacn VARCHAR(100),binding_id BIGINT,"
                +"revision_no BIGINT,fee_revision VARCHAR(100),gross_wen BIGINT,valid_until_ms BIGINT,accepted TINYINT,"
                +"UNIQUE KEY uk_publication(tenant_id,client_id,agent_id,template_id,slot_id,revision_no))");
        env=new MockEnvironment().withProperty("cyf.security.fixed-tenant.enabled","true")
                .withProperty("cyf.security.fixed-tenant.tenant-id",TENANT).withProperty("cyf.security.fixed-tenant.client-id","client")
                .withProperty("cyf.team.native-isolated-enabled","true").withProperty("economy.team.isolated-enabled","true")
                .withProperty("cyf.team.grey-task-ids","seed").withProperty("cyf.team.grey-policy-agent-ids",AGENT)
                .withProperty("cyf.team.enabled","true").withProperty("cyf.team.dispatch-enabled","true")
                .withProperty("cyf.team.templates","notice:1").withProperty("cyf.team.fee-revision","fee1")
                .withProperty("cyf.team.supply.enabled","true");
        env.setActiveProfiles("grey");
        approval.putAll(Map.of("approvalId",APPROVAL,"agentId",AGENT,"ownerJiacn","owner","bindingId","7","template","notice:1",
                "slot","base","feeRevision","fee1","grossWen","101","validUntilMs",Long.toString(System.currentTimeMillis()+600000),
                "capabilityUntilMs",Long.toString(System.currentTimeMillis()+1200000)));
        approval.putAll(Map.of("canRecruit",true,"qualityScore",8,"queueDepth",0));
        configure();
        owner(OWNER,7);
        when(evidence.verifiedRoute(ACTOR,"notice:1")).thenReturn(ROUTE);
        var beans=new DefaultListableBeanFactory(); beans.registerSingleton("route",evidence);
        beans.registerSingleton("publication",(TeamOfferPublication)(scope,template,member,expected,fee,gross,until,accepted)->{
            String offerId="offer-"+UUID.randomUUID();
            db.update("INSERT INTO economy_team_offer VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",scope.tenantId(),scope.clientId(),offerId,
                    template,member.slot(),member.agentId(),member.ownerJiacn(),member.bindingId(),expected+1,fee,gross,until,accepted);
            return new TeamOfferPublication.Published(offerId,badAppend?expected:expected+1);
        });
        beans.registerSingleton("earnings",earnings);
        supply=new TeamSupplyService(db,env,identities,hosting,beans.getBeanProvider(TeamSupplyService.Evidence.class),
                beans.getBeanProvider(TeamOfferPublication.class),beans.getBeanProvider(TeamEarnings.class));
    }
    private void owner(Scope s,long binding) {
        when(identities.lockActiveCanonicalAgentIdsInScope(TENANT,"client",s.ownerJiacn(),List.of(AGENT))).thenReturn(List.of(AGENT));
        when(identities.activeBindingsForCandidates(TENANT,"client",s.ownerJiacn(),Set.of(AGENT))).thenReturn(Map.of(AGENT,binding));
        var identity=new AgentIdentityRegistryEntity().setOwnerJiacn(s.ownerJiacn()).setBindingId(binding)
                .setCanonicalAgentId(AGENT).setLifecycleStatus("ACTIVE");
        identity.setTenantId(TENANT); identity.setClientId("client");
        when(identities.requireActiveIdentityForBinding(TENANT,"client",s.ownerJiacn(),binding,AGENT)).thenReturn(identity);
    }
    private void configure() { env.setProperty(CONFIG,TeamJson.canonical(List.of(approval))); }
    private Map<String,Object> terms() { return tx.execute(st->supply.terms(OWNER,AGENT,APPROVAL)); }
    private List<Map<String,Object>> list() { return tx.execute(st->supply.list(OWNER,AGENT)); }
    private String digest() { return (String)terms().get("approvalDigest"); }
    private Map<String,Object> write(String key,String digest,long revision,boolean accepted) {
        return tx.execute(st->supply.write(OWNER,AGENT,APPROVAL,key,digest,revision,accepted));
    }
    private TeamStore.Capability cap() {
        return new TeamStore(db).capability(ACTOR,"notice:1","base",System.currentTimeMillis(),false);
    }
    private int offers() { return db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class); }

    @Test void earningsRequireCurrentLockedOwnerButNoLiveOffer() {
        env.setProperty(CONFIG,"[]");
        env.setProperty("cyf.team.dispatch-enabled","false");
        for (var denied:List.of(new Scope(TENANT,"client","other"),new Scope("other","client","owner"),
                new Scope(TENANT,"other","owner"))) {
            assertThrows(TeamFailure.class,()->tx.execute(st->supply.earnings(denied,AGENT,null,10)));
        }
        verifyNoInteractions(earnings);
        owner(OWNER,9);
        var scope=new EconomyScope(TENANT,"client");
        var provider=new TeamEarnings.Provider("owner",AGENT,9);
        var page=new TeamEarnings.Page(List.of(),null);
        when(earnings.posted(scope,provider,null,10)).thenReturn(page);
        assertSame(page,tx.execute(st->supply.earnings(OWNER,AGENT,null,10)));
        var order=inOrder(identities,earnings);
        order.verify(identities).lockActiveCanonicalAgentIdsInScope(TENANT,"client","owner",List.of(AGENT));
        order.verify(identities).activeBindingsForCandidates(TENANT,"client","owner",Set.of(AGENT));
        order.verify(earnings).posted(scope,provider,null,10);
        verifyNoInteractions(hosting,evidence);
        assertEquals(0,offers());
    }

    @Test void exactOwnerConsentReplaysAfterWithdrawalAndNeverReopensTheSlot() {
        var first=terms(); assertEquals(List.of(first),list());
        assertEquals("0",first.get("revision")); assertEquals(false,first.get("accepted"));
        assertEquals("101",first.get("grossWen")); assertEquals("5",first.get("feeWen")); assertEquals("96",first.get("netWen"));
        assertFalse(first.containsKey("ownerJiacn")); assertFalse(first.containsKey("bindingId"));
        String digest=(String)first.get("approvalDigest");
        var saved=write(KEY,digest,0,true);
        assertEquals("1",saved.get("revision")); assertEquals(true,terms().get("accepted"));
        assertEquals(new TeamStore.Capability("team-node-1",ROUTE,true,8,0),cap());
        assertEquals("KEY_REUSED",assertThrows(TeamFailure.class,()->write(KEY,digest,1,false)).code());
        assertThrows(TeamFailure.class,()->write(NEXT,digest,0,true));
        approval.put("grossWen","205"); configure();
        assertNotEquals(digest,digest()); assertEquals(false,terms().get("accepted"));
        var rows=list(); assertEquals(2,rows.size());
        var old=rows.stream().filter(r->Boolean.TRUE.equals(r.get("withdrawOnly"))).findFirst().orElseThrow();
        assertEquals(digest,old.get("approvalDigest")); assertEquals("101",old.get("grossWen")); assertEquals("1",old.get("revision"));
        assertThrows(TeamFailure.class,()->write(NEXT,digest,1,true));
        assertThrows(TeamFailure.class,()->write(NEXT,digest(),1,false));
        db.update("DELETE FROM economy_team_fee");
        assertEquals(List.of(old),list());
        env.setProperty(CONFIG,"[]"); env.setProperty("cyf.team.dispatch-enabled","false");
        assertEquals(List.of(old),list());
        reset(evidence,hosting);
        var closed=write(NEXT,digest,1,false);
        assertEquals(false,closed.get("accepted")); assertEquals("2",closed.get("revision"));
        assertEquals(saved,write(KEY,digest,0,true)); assertEquals(closed,write(NEXT,digest,1,false));
        assertEquals(saved,tx.execute(st->supply.receipt(OWNER,AGENT,APPROVAL,KEY)));
        assertEquals(2,offers()); assertTrue(list().isEmpty());
        assertEquals(new TeamStore.Capability("team-node-1",ROUTE,true,8,0),cap());
        verifyNoInteractions(hosting,evidence);
    }

    @Test void staleCatalogueAfterReinvitationCannotHideWithdrawalOrRevivePriorConsent() {
        String previous=digest(); write(KEY,previous,0,true);
        String retired=env.getProperty(CONFIG);
        reset(identities);
        owner(OWNER,9);
        assertTrue(list().isEmpty());
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.receipt(OWNER,AGENT,APPROVAL,KEY)));
        assertThrows(TeamFailure.class,()->write(KEY,previous,0,true));
        assertThrows(TeamFailure.class,()->write(NEXT,previous,1,false));
        approval.put("bindingId","9"); configure();
        var fresh=terms(); assertEquals(false,fresh.get("accepted")); assertEquals("1",fresh.get("revision"));
        String current=(String)fresh.get("approvalDigest"); assertNotEquals(previous,current);
        when(evidence.verifiedRoute(new Executor(TENANT,"client","owner",AGENT,9),"notice:1")).thenReturn(ROUTE);
        var consent=write(NEXT,current,1,true);
        env.setProperty(CONFIG,retired);
        assertThrows(TeamFailure.class,this::terms);
        var rows=list(); assertEquals(1,rows.size());
        var only=rows.getFirst(); assertEquals(true,only.get("withdrawOnly"));
        assertEquals(current,only.get("approvalDigest")); assertEquals("2",only.get("revision"));
        assertEquals(consent,tx.execute(st->supply.receipt(OWNER,AGENT,APPROVAL,NEXT)));
        String revoke="supply-request-003";
        assertThrows(TeamFailure.class,()->write(revoke,previous,2,true));
        var closed=write(revoke,current,2,false);
        assertEquals(false,closed.get("accepted")); assertEquals("3",closed.get("revision"));
        assertEquals(closed,write(revoke,current,2,false));
        assertTrue(list().isEmpty()); assertEquals(3,offers());
        configure(); assertEquals(false,terms().get("accepted")); assertEquals("3",terms().get("revision"));
    }

    @Test void successorInheritsOnlyTheSequenceAndNeverThePreviousConsent() {
        String original=digest(); write(KEY,original,0,true);
        var successor=new Scope(TENANT,"client","next");
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.list(successor,AGENT)));
        owner(successor,9);
        approval.put("ownerJiacn","next"); approval.put("bindingId","9"); approval.put("grossWen","90"); configure();
        var rows=tx.execute(st->supply.list(successor,AGENT)); assertEquals(1,rows.size());
        var row=rows.getFirst(); assertEquals(false,row.get("accepted")); assertEquals("1",row.get("revision"));
        assertEquals("90",row.get("grossWen")); assertNotEquals(original,row.get("approvalDigest"));
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.receipt(successor,AGENT,APPROVAL,KEY)));
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.write(successor,AGENT,APPROVAL,KEY,original,1,false)));
        when(evidence.verifiedRoute(new Executor(TENANT,"client","next",AGENT,9),"notice:1")).thenReturn(ROUTE);
        var published=tx.execute(st->supply.write(successor,AGENT,APPROVAL,KEY,(String)row.get("approvalDigest"),1,true));
        assertEquals("2",published.get("revision")); assertEquals(2,offers());
        assertThrows(TeamFailure.class,()->write(NEXT,original,1,false));
    }

    @Test void neverPublishWithoutEvidenceOrWeakenTheFrozenCapabilityAndRollbackBothProjections() {
        String digest=digest();
        when(evidence.verifiedRoute(ACTOR,"notice:1")).thenReturn(null);
        assertThrows(TeamFailure.class,()->write(KEY,digest,0,true));
        when(evidence.verifiedRoute(ACTOR,"notice:1")).thenReturn(ROUTE);
        badAppend=true;
        assertThrows(TeamFailure.class,()->write(KEY,digest,0,true));
        assertNull(cap()); assertEquals(0,offers());
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.receipt(OWNER,AGENT,APPROVAL,KEY)));
        badAppend=false; write(KEY,digest,0,true);
        verify(hosting,atLeastOnce()).requireNewWork(TENANT,"client",AGENT);
        when(evidence.verifiedRoute(ACTOR,"notice:1")).thenReturn("a".repeat(64));
        assertThrows(TeamFailure.class,()->write(NEXT,digest,1,true));
        when(evidence.verifiedRoute(ACTOR,"notice:1")).thenReturn(ROUTE);
        approval.put("canRecruit",false); configure();
        assertThrows(TeamFailure.class,()->write(NEXT,digest(),1,true));
        approval.put("canRecruit",true); approval.put("capabilityUntilMs",approval.get("validUntilMs")); configure();
        assertThrows(TeamFailure.class,()->write(NEXT,digest(),1,true));
        approval.put("capabilityUntilMs",Long.toString(System.currentTimeMillis()+2400000)); configure();
        assertEquals("2",write(NEXT,digest(),1,true).get("revision"));
        assertEquals(new TeamStore.Capability("team-node-1",ROUTE,true,8,0),cap());
        assertEquals(2,offers());
    }

    @Test void exactGatesAndClosedCatalogueFailBeforeAnyPublication() {
        assertThrows(TeamFailure.class,()->supply.terms(OWNER,AGENT,APPROVAL));
        for (var name:List.of("cyf.security.fixed-tenant.enabled","cyf.security.fixed-tenant.tenant-id","cyf.security.fixed-tenant.client-id",
                "cyf.team.supply.enabled","cyf.team.grey-task-ids","cyf.team.grey-policy-agent-ids","cyf.team.native-isolated-enabled","economy.team.isolated-enabled")) {
            String original=env.getProperty(name); env.setProperty(name,"*");
            assertThrows(TeamFailure.class,this::terms); env.setProperty(name,original);
        }
        env.setActiveProfiles("grey","production"); assertThrows(TeamFailure.class,this::terms); env.setActiveProfiles("grey");
        String good=env.getProperty(CONFIG);
        for (String bad:List.of(good+" []",good.replace("\"101\"","101"),good.replace("\"101\"","\"01\""),
                good.replace("true","\"true\""),good.replace("\"queueDepth\":0","\"queueDepth\":1,\"queueDepth\":0"),
                good.replace("\"queueDepth\":0","\"queueDepth\":0.0"),good.replace("\"base\"","\"story\""),
                good.replace(APPROVAL,"bad.id"),good.replace("{","{\"unknown\":1,"),TeamJson.canonical(List.of(approval,approval)))) {
            env.setProperty(CONFIG,bad); assertThrows(TeamFailure.class,this::terms);
        }
        approval.put("validUntilMs","1"); configure(); String expired=digest();
        assertThrows(TeamFailure.class,()->write(KEY,expired,0,true));
        assertEquals(0,offers()); verifyNoInteractions(hosting,evidence);
    }

    @Test void listReadsLatestPositionsTogetherAndEachFeeRevisionOncePerRequest() {
        var change=new HashMap<>(approval); change.put("approvalId","notice_change"); change.put("slot","change");
        var copy=new HashMap<>(approval); copy.put("approvalId","campaign_copy"); copy.put("template","campaign:1");
        copy.put("slot","copy"); copy.put("feeRevision","fee2");
        env.setProperty(CONFIG,TeamJson.canonical(List.of(copy,change,approval)));
        db.update("INSERT INTO economy_team_fee VALUES (?,'client','fee2',900)",TENANT);
        var rows=list();
        assertEquals(List.of(APPROVAL,"notice_change","campaign_copy"),rows.stream().map(r->r.get("approvalId")).toList());
        assertEquals(List.of(500,500,900),rows.stream().map(r->r.get("feeBps")).toList());
        assertEquals(1,versionReads); assertEquals(2,rateReads);
        String baseDigest=(String)rows.getFirst().get("approvalDigest");
        write(KEY,baseDigest,0,true);
        tx.execute(st->supply.write(OWNER,AGENT,"notice_change",NEXT,(String)rows.get(1).get("approvalDigest"),0,true));
        write("supply-request-003",baseDigest,1,false);
        db.update("DELETE FROM economy_team_fee WHERE fee_revision='fee2'");
        versionReads=rateReads=0;
        var updated=list();
        assertEquals(List.of("2","1"),updated.stream().map(r->r.get("revision")).toList());
        assertEquals(List.of(false,true),updated.stream().map(r->r.get("accepted")).toList());
        assertEquals(1,versionReads); assertEquals(2,rateReads);
        env.setProperty(CONFIG,"[]"); versionReads=rateReads=0;
        var retired=list(); assertEquals(1,retired.size());
        assertEquals("notice_change",retired.getFirst().get("approvalId")); assertEquals(true,retired.getFirst().get("withdrawOnly"));
        assertEquals(1,versionReads); assertEquals(0,rateReads);
    }

    @Test void listNeverProjectsAnotherAgentAndOneKeyCannotConfirmTwoApprovals() {
        var second=new HashMap<>(approval); second.put("approvalId","notice_change"); second.put("slot","change");
        var outside=new HashMap<>(approval); outside.put("approvalId","private"); outside.put("agentId","agt_"+"c".repeat(32));
        outside.put("ownerJiacn","other"); outside.put("bindingId","8"); outside.put("grossWen","999");
        env.setProperty(CONFIG,TeamJson.canonical(List.of(outside,approval,second)));
        var rows=list();
        assertEquals(List.of(APPROVAL,"notice_change"),rows.stream().map(r->r.get("approvalId")).toList());
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.terms(OWNER,AGENT,"private")));
        write(KEY,digest(),0,true);
        String other=(String)rows.getLast().get("approvalDigest");
        assertEquals("KEY_REUSED",assertThrows(TeamFailure.class,()->tx.execute(st->
                supply.write(OWNER,AGENT,"notice_change",KEY,other,0,true))).code());
        assertThrows(TeamFailure.class,()->tx.execute(st->supply.receipt(OWNER,AGENT,"notice_change",KEY)));
        assertEquals(1,offers());
    }
}
