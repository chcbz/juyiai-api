package cn.jia.economy.team;

import cn.jia.economy.api.EconomyWalletService;
import cn.jia.economy.common.EconomyJournalType;
import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.config.EconomyPreviewProperties;
import cn.jia.economy.config.EconomySchemaInitializer;
import cn.jia.economy.exception.EconomyPostingException;
import cn.jia.economy.mapper.EconomyLedgerMapper;
import cn.jia.economy.mapper.EconomyTaskBillingMapper;
import cn.jia.economy.service.*;
import cn.jia.economy.service.impl.EconomyPostingServiceImpl;
import cn.jia.economy.service.impl.TaskBillingServiceImpl;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TaskBillingService;
import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamBilling;
import cn.jia.economy.task.TeamEarnings;
import cn.jia.economy.task.TeamBilling.*;
import cn.jia.economy.task.TeamMeterReconciliation;
import cn.jia.economy.task.TeamMeterReconciliation.Result;
import cn.jia.economy.task.TeamOfferPublication;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="CYF_REVIEW_MYSQLD",matches=".+")
class TeamBillingMySqlTest extends TeamMySqlFixture {
    private static final Task A = new Task(new EconomyScope("t","c"),"buyer","task1");
    private static final Task B = new Task(A.scope(),"buyer","task2");
    private static final String PLAN="a".repeat(64), NEW="b".repeat(64), BATCH="c".repeat(64);
    private static final Member COPY=member("copy",1), STORY=member("story",2), FAQ=member("faq",3), ALT=member("story",4);
    private static final List<Member> PAIR=List.of(COPY,STORY);
    private static Member member(String slot,int id) {
        return new Member(slot,"agt_"+Integer.toString(id).repeat(32),"provider",id);
    }
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private TransactionTemplate tx;
    private EconomyLedgerMapper ledger;
    private EconomyPostingService posting;
    private EconomyPreviewGate gate;
    private TaskBillingService ordinary;
    private TeamBilling funds;
    private TeamEarnings earnings;
    private TeamOfferPublication offers;
    private Usage usage;
    private TeamMeterReconciliation meter;

    private void applyTeamSchema() {
        new ResourceDatabasePopulator(new ClassPathResource("db/economy-team-v2.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
    }

    @BeforeEach void setup() throws Exception {
        db=database();
        var source=Objects.requireNonNull(db.getDataSource());
        new EconomySchemaInitializer(db).afterPropertiesSet();
        applyTeamSchema();
        applyTeamSchema();
        db.execute("CREATE TABLE test_root(id VARCHAR(100) PRIMARY KEY, closed INT NOT NULL) ENGINE=InnoDB");
        db.update("INSERT INTO test_root VALUES ('task1',0),('task2',0)");
        var config=new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(EconomyLedgerMapper.class);
        config.addMapper(EconomyTaskBillingMapper.class);
        var factory=new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var session=new SqlSessionTemplate(factory.getObject());
        ledger=session.getMapper(EconomyLedgerMapper.class);
        manager=new DataSourceTransactionManager(source);
        tx=new TransactionTemplate(manager);
        gate=new EconomyPreviewGate(new EconomyPreviewProperties(true,List.of(new EconomyPreviewProperties.AllowedScope("t","c"))));
        posting=new EconomyPostingServiceImpl(ledger,manager,gate);
        funds=billing(posting);
        earnings=(TeamEarnings)proxy(new TeamEarningsService(db,gate));
        offers=(TeamOfferPublication)proxy(new TeamOfferPublicationService(db,gate));
        ordinary=new TaskBillingServiceImpl(session.getMapper(EconomyTaskBillingMapper.class),ledger,posting,new ObjectMapper(),null);
        usage=usageOn("2026-12-27");
        meter=(TeamMeterReconciliation)proxy(new TeamMeterReconciliationService(db,gate));
        db.update("INSERT INTO economy_team_fee VALUES ('t','c','fee1',500)");
        db.update("INSERT INTO economy_team_control VALUES ('t','c',1,1,1,'fee1',10,10,4,10,0)");
        account("wallet","USER","buyer","payer",0,"AVAILABLE",1000);
        for (var m : List.of(COPY,STORY,FAQ,ALT)) {
            account("earn"+m.bindingId(),"AGENT",m.ownerJiacn(),m.agentId(),m.bindingId(),"EARNINGS",0);
            offer(m,1,switch(m.slot()) {case "copy" -> 101; case "faq" -> 40; default -> 59;});
        }
    }

    private void account(String id,String type,String owner,String principal,long binding,String purpose,long amount) {
        db.update("INSERT INTO economy_account(account_id,owner_type,owner_id,purpose,currency,balance_wen,allow_negative,"
                + "status,version,tenant_id,client_id,create_time,update_time) VALUES(?,?,?,?,'WEN',?,0,'ACTIVE',0,'t','c',1,1)",
                id,type,principal,purpose,amount);
        db.update("INSERT INTO economy_team_eligibility VALUES ('t','c',?,?,?,?,?,'SYNTHETIC_UNRESTRICTED')",type,principal,owner,binding,id);
    }
    private void offer(Member m,long revision,long price) {
        for (String template : List.of("campaign:1","campaign-trio:1")) {
            db.update("INSERT INTO economy_team_offer VALUES ('t','c',?,?,?,?,?,?,?,'fee1',?,?,1)",
                    template+"-"+m.bindingId()+"-"+revision,template,m.slot(),m.agentId(),m.ownerJiacn(),m.bindingId(),revision,price,Long.MAX_VALUE);
        }
    }
    private Object proxy(Object instance) {
        var p=new ProxyFactory(instance);
        p.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));
        return p.getProxy();
    }
    private TeamBilling billing(EconomyPostingService service) {
        return (TeamBilling)proxy(new TeamBillingService(db,ledger,service,gate,new ObjectMapper()));
    }
    private Usage usageOn(String day) {
        return (Usage)proxy(new TeamUsageService(db,gate,Clock.fixed(Instant.parse(day+"T12:00:00Z"),ZoneOffset.UTC)));
    }
    private Usage meteredOn(String day) {
        return (Usage)proxy(new TeamUsageService(db,gate,Clock.fixed(Instant.parse(day+"T12:00:00Z"),ZoneOffset.UTC),true));
    }
    private <T> T locked(Task task,Supplier<T> action) {
        return tx.execute(status->{
            db.queryForObject("SELECT closed FROM test_root WHERE id=? FOR UPDATE",Integer.class,task.taskId());
            return action.get();
        });
    }
    private void mutate(Task task,Runnable action) { locked(task,()->{action.run();return true;}); }
    private Quote quote(Task task,List<Member> members,String plan) {
        return locked(task,()->funds.quote(task,"payer",members.size()==3 ? "campaign-trio:1" : "campaign:1",plan,members,Long.MAX_VALUE));
    }
    private Quote replacement(Receipt base,List<Member> members,String plan) {
        return locked(A,()->funds.quoteReplacement(A,"payer",members.size()==3 ? "campaign-trio:1" : "campaign:1",
                plan,members,Long.MAX_VALUE,base.allocationRevision(),base.allocationDigest()));
    }
    private Receipt reassign(Receipt base,Quote next) {
        return locked(A,()->funds.reassign(A,"payer",base.allocationRevision(),base.allocationDigest(),next.quoteId(),next.planDigest()));
    }
    private Receipt hold(Task task,Quote q) { return locked(task,()->funds.hold(task,"payer",q.quoteId(),q.planDigest())); }
    private Receipt start(Task task) { return hold(task,quote(task,PAIR,PLAN)); }
    private Receipt capture(Receipt held) {
        return locked(A,()->funds.captureSplit(A,held.allocationRevision(),held.allocationDigest(),"delivery",1,BATCH));
    }
    private long number(String sql) { return db.queryForObject(sql,Long.class); }
    private long balance(String id) { return db.queryForObject("SELECT balance_wen FROM economy_account WHERE account_id=?",Long.class,id); }

    private TeamOfferPublication.Published publish(Member m,long revision,long gross) {
        return tx.execute(status->offers.append(A.scope(),"campaign:1",m,revision,"fee1",gross,Long.MAX_VALUE,true));
    }
    private TeamOfferPublication.Published withdraw(Member m,long revision) {
        return tx.execute(status->offers.append(A.scope(),"campaign:1",m,revision,null,0,0,false));
    }
    private Set<Member> available(List<Member> members) {
        var read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        return read.execute(status->funds.availableOffers(A,"campaign:1",members));
    }

    @Test void firstPublicationIsSerializedPerStreamAndRollsBackWithCaller() throws Exception {
        var otherSlot=new Member("story",COPY.agentId(),COPY.ownerJiacn(),COPY.bindingId());
        assertThrows(TaskBillingException.class,()->withdraw(otherSlot,0));
        assertThrows(TaskBillingException.class,()->publish(otherSlot,1,11));
        Supplier<Boolean> first=()->publish(otherSlot,0,11).revision()==1;
        assertEquals(1,race(first,first));
        assertThrows(TaskBillingException.class,()->publish(otherSlot,0,12));
        var second=publish(otherSlot,1,12);
        assertEquals(2,second.revision());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer WHERE offer_id=? AND accepted=1"
                + " AND revision_no=2 AND gross_wen=12 AND slot_id='story' AND agent_id=?",Integer.class,second.offerId(),COPY.agentId()));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_offer WHERE revision_no=1 AND gross_wen=11"));
        tx.executeWithoutResult(status->{
            assertEquals(3,withdraw(otherSlot,2).revision());
            status.setRollbackOnly();
        });
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_offer WHERE revision_no=3"));
        assertEquals(Set.of(COPY,otherSlot),available(List.of(COPY,otherSlot)));
        assertEquals(5,number("SELECT COUNT(*) FROM economy_account"));
        assertEquals(1000,number("SELECT SUM(balance_wen) FROM economy_account"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction"));
    }

    @Test void publicationRequiresSameWritableTransactionExactScopeTariffAndDedicatedEarnings() {
        assertThrows(IllegalTransactionStateException.class,()->offers.append(A.scope(),"campaign:1",COPY,1,"fee1",1,Long.MAX_VALUE,true));
        assertThrows(IllegalTransactionStateException.class,()->funds.availableOffers(A,"campaign:1",PAIR));
        var read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        assertThrows(IllegalStateException.class,()->read.execute(status->offers.append(A.scope(),"campaign:1",COPY,1,"fee1",1,Long.MAX_VALUE,true)));
        var other=database();
        assertThrows(IllegalStateException.class,()->tx.execute(status->{
            other.queryForObject("SELECT 1",Integer.class);
            return new TeamOfferPublicationService(other,gate).append(A.scope(),"campaign:1",COPY,1,"fee1",1,Long.MAX_VALUE,true);
        }));
        assertThrows(EconomyPostingException.class,()->tx.execute(status->offers.append(new EconomyScope("t","C"),
                "campaign:1",COPY,1,"fee1",1,Long.MAX_VALUE,true)));
        assertThrows(TaskBillingException.class,()->publish(COPY,1,0));
        assertThrows(TaskBillingException.class,()->publish(new Member("copy",COPY.agentId(),"other",1),1,1));
        assertThrows(TaskBillingException.class,()->publish(new Member("copy",COPY.agentId(),"provider",2),1,1));
        assertThrows(TaskBillingException.class,()->tx.execute(status->offers.append(A.scope(),"campaign:1",COPY,1,"fee2",1,Long.MAX_VALUE,true)));
        assertThrows(TaskBillingException.class,()->tx.execute(status->offers.append(A.scope(),"campaign:1",COPY,1,"fee1",1,1,true)));
        db.update("UPDATE economy_team_fee SET fee_bps=10000");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,1));
        assertTrue(available(PAIR).isEmpty());
        db.update("UPDATE economy_team_fee SET fee_bps=500");
        db.update("UPDATE economy_team_control SET synthetic_only=0");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,1));
        assertThrows(TaskBillingException.class,()->withdraw(COPY,1));
        db.update("UPDATE economy_team_control SET synthetic_only=1,signing=0");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,1));
        assertTrue(available(PAIR).isEmpty());
        db.update("UPDATE economy_team_control SET signing=1");
        db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE account_id='earn1'");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,1));
        assertEquals(Set.of(STORY),available(PAIR));
        db.update("UPDATE economy_team_eligibility SET funds_class='SYNTHETIC_UNRESTRICTED' WHERE account_id='earn1'");
        db.update("DELETE FROM economy_account WHERE account_id='earn1'");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,1));
        assertEquals(4,number("SELECT COUNT(*) FROM economy_account"));
        assertEquals(8,number("SELECT COUNT(*) FROM economy_team_offer"));
    }

    @Test void withdrawalNeedsStreamIdentityAndRevisionButNotLiveEarnings() {
        db.update("UPDATE economy_account SET status='FROZEN' WHERE account_id='earn1'");
        db.update("DELETE FROM economy_team_eligibility WHERE account_id='earn2'");
        assertThrows(TaskBillingException.class,()->publish(COPY,1,101));
        assertThrows(TaskBillingException.class,()->publish(STORY,1,59));
        assertThrows(TaskBillingException.class,()->withdraw(new Member("copy",COPY.agentId(),"wrong",1),1));
        assertThrows(TaskBillingException.class,()->withdraw(new Member("copy",COPY.agentId(),"provider",2),1));
        assertThrows(TaskBillingException.class,()->withdraw(COPY,0));
        assertEquals(2,withdraw(COPY,1).revision());
        assertEquals(2,withdraw(STORY,1).revision());
        assertThrows(TaskBillingException.class,()->withdraw(COPY,1));
        assertThrows(TaskBillingException.class,()->withdraw(COPY,2));
        assertEquals(2,number("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=0 AND revision_no=2"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction"));
    }

    @Test void advisoryChecksOnlyTheHeadAndWithdrawalCopiesExpiredTermsEvenWhenStopped() {
        var candidates=new ArrayList<Member>();
        for (int i=0;i<130;i++) candidates.add(new Member("copy",COPY.agentId(),COPY.ownerJiacn(),10+i));
        assertTrue(available(candidates).isEmpty());
        candidates.addAll(List.of(COPY,COPY,STORY,FAQ,ALT));
        assertEquals(Set.of(COPY,STORY,FAQ,ALT),available(candidates));
        db.update("INSERT INTO economy_team_offer VALUES ('t','c','expired','campaign:1','copy',?,'provider',1,2,'fee1',120,1,1)",COPY.agentId());
        db.update("UPDATE economy_account SET status='FROZEN' WHERE account_id='earn3'");
        db.update("UPDATE economy_team_eligibility SET binding_id=99 WHERE account_id='earn4'");
        assertEquals(Set.of(STORY),available(candidates));
        assertThrows(TaskBillingException.class,()->quote(A,PAIR,PLAN));
        db.update("UPDATE economy_team_control SET signing=0,dispatching=0,tripped=1,fee_revision='missing'");
        assertTrue(available(candidates).isEmpty());
        assertThrows(TaskBillingException.class,()->publish(COPY,2,130));
        assertThrows(TaskBillingException.class,()->withdraw(COPY,1));
        var marker=withdraw(COPY,2);
        assertEquals(3,marker.revision());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer WHERE offer_id=? AND accepted=0"
                + " AND fee_revision='fee1' AND gross_wen=120 AND valid_until_ms=1",Integer.class,marker.offerId()));
        db.update("UPDATE economy_team_control SET signing=1,dispatching=1,tripped=0,fee_revision='fee1'");
        assertEquals(Set.of(STORY),available(candidates));
        assertThrows(TaskBillingException.class,()->quote(A,PAIR,PLAN));
        assertEquals(Set.of(COPY),locked(A,()->funds.availableOffers(A,"campaign-trio:1",List.of(COPY))));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_quote"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_charge"));
        db.execute("RENAME TABLE economy_team_offer TO missing_offers");
        assertThrows(DataAccessException.class,()->available(PAIR));
    }

    @Test void previewRetrievalKeepsFrozenPriceButSeesWithdrawalAcrossReopeningAndOldSnapshot() {
        var q=quote(A,PAIR,PLAN);
        publish(COPY,1,120);
        var read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.executeWithoutResult(status->{
            assertTrue(funds.previewAvailable(A,"payer",q.quoteId(),PLAN));
            assertFalse(funds.previewAvailable(A,"other",q.quoteId(),PLAN));
            assertFalse(funds.previewAvailable(B,"payer",q.quoteId(),PLAN));
            assertFalse(funds.previewAvailable(A,"payer",q.quoteId(),NEW));
        });
        var independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        mutate(A,()->{
            assertEquals(0,number("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=0"));
            independent.executeWithoutResult(status->{
                withdraw(COPY,2);
                publish(COPY,3,101);
            });
            assertFalse(funds.previewAvailable(A,"payer",q.quoteId(),PLAN));
        });
        assertEquals(1,number("SELECT COUNT(*) FROM economy_task_quote"));
        assertEquals(160,number("SELECT amount_wen FROM economy_task_quote"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_charge"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(1000,balance("wallet"));
    }

    @Test void previewRechecksOriginalTermsAndAccountsAndNeverAcceptsReplacement() {
        var q=quote(A,PAIR,PLAN);
        for (String sql : List.of(
                "UPDATE economy_task_quote SET amount_wen=161",
                "UPDATE economy_team_fee SET fee_bps=501",
                "UPDATE economy_team_offer SET gross_wen=102 WHERE offer_id='campaign:1-1-1'",
                "UPDATE economy_team_eligibility SET binding_id=99 WHERE account_id='earn2'",
                "UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE account_id='wallet'",
                "UPDATE economy_account SET status='FROZEN' WHERE account_id='earn1'",
                "UPDATE economy_account SET status='FROZEN' WHERE account_id='wallet'")) {
            tx.executeWithoutResult(status->{
                assertEquals(1,db.update(sql));
                assertFalse(funds.previewAvailable(A,"payer",q.quoteId(),PLAN),sql);
                assertFalse(status.isRollbackOnly());
                status.setRollbackOnly();
            });
        }
        var next=replacement(hold(A,q),List.of(COPY,ALT),NEW);
        assertFalse(locked(A,()->funds.previewAvailable(A,"payer",next.quoteId(),NEW)));
    }

    @Test void completeBandPublishesOnlyTheCheapestWithinBudgetAndPreservesTieOrder() {
        var band=List.of(new Proposal(PLAN,PAIR),new Proposal(NEW,List.of(COPY,ALT)));
        assertThrows(IllegalTransactionStateException.class,()->funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,160));
        assertTrue(locked(A,()->funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,159)).isEmpty());
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_quote"));
        var tied=locked(A,()->funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,160)).orElseThrow();
        assertEquals(PLAN,tied.planDigest());
        assertEquals(1,number("SELECT COUNT(*) FROM economy_task_quote"));
        publish(ALT,1,49);
        var cheaper=locked(A,()->funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,160)).orElseThrow();
        assertEquals(NEW,cheaper.planDigest());
        assertEquals(150,cheaper.totalWen());
        assertEquals(ALT,cheaper.lines().getLast().member());
        assertEquals(2,number("SELECT COUNT(*) FROM economy_task_quote"));
        assertTrue(locked(A,()->funds.previewAvailable(A,"payer",tied.quoteId(),PLAN)));
        assertEquals(1000,balance("wallet"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(150,hold(A,cheaper).totalWen());
        assertEquals(850,balance("wallet"));
    }

    @Test void failedLaterOfferOrAbortedOuterTransactionLeavesNoPublishedQuote() {
        var band=List.of(new Proposal(PLAN,PAIR),new Proposal(NEW,List.of(COPY,ALT)));
        assertThrows(IllegalStateException.class,()->mutate(A,()->{
            assertTrue(funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,160).isPresent());
            assertEquals(1,number("SELECT COUNT(*) FROM economy_task_quote"));
            throw new IllegalStateException("stop before saving plan");
        }));
        withdraw(ALT,1);
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.quoteBest(A,"payer","campaign:1",band,Long.MAX_VALUE,160)));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_quote"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(1000,balance("wallet"));
    }

    @Test void selectionUsesCurrentHeadsAfterSnapshotAndCanQuoteAndHoldTheSurvivors() {
        withdraw(ALT,1);
        var independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var rr=new TransactionTemplate(manager);
        rr.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        rr.executeWithoutResult(status->mutate(A,()->{
            var pool=List.of(COPY,STORY,ALT);
            assertEquals(Set.of(COPY,STORY),funds.availableOffers(A,"campaign:1",pool));
            independent.executeWithoutResult(other->{
                withdraw(STORY,1);
                publish(ALT,2,65);
            });
            assertEquals(Set.of(COPY,ALT),funds.selectableOffers(A,"campaign:1",pool));
            assertEquals(0,number("SELECT COUNT(*) FROM economy_task_quote"));
            var q=funds.quote(A,"payer","campaign:1",PLAN,List.of(COPY,ALT),Long.MAX_VALUE);
            assertEquals(166,funds.hold(A,"payer",q.quoteId(),PLAN).totalWen());
        }));
        assertEquals(834,balance("wallet"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_transaction"));
    }

    @Test void selectionRejectsExpiredHeadAndNewlyRestrictedOrFrozenEarningsWithoutFallback() {
        var independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        mutate(A,()->{
            var pool=List.of(COPY,STORY,FAQ,ALT,ALT,new Member("story",ALT.agentId(),"other",4));
            assertEquals(Set.of(COPY,STORY,FAQ,ALT),funds.availableOffers(A,"campaign:1",pool));
            independent.executeWithoutResult(status->{
                db.update("INSERT INTO economy_team_offer VALUES ('t','c','expired','campaign:1','copy',?,'provider',1,2,'fee1',120,1,1)",COPY.agentId());
                db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE account_id='earn2'");
                db.update("UPDATE economy_account SET status='FROZEN' WHERE account_id='earn3'");
            });
            assertEquals(Set.of(ALT),funds.selectableOffers(A,"campaign:1",pool));
        });
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_quote"));
    }

    @Test void newChecksRequireTransactionAndPropagateStorageFailures() {
        var q=quote(A,PAIR,PLAN);
        assertThrows(IllegalTransactionStateException.class,()->funds.previewAvailable(A,"payer",q.quoteId(),PLAN));
        assertThrows(IllegalTransactionStateException.class,()->funds.selectableOffers(A,"campaign:1",PAIR));
        db.update("UPDATE economy_team_control SET signing=0");
        mutate(A,()->{
            assertFalse(funds.previewAvailable(A,"payer",q.quoteId(),PLAN));
            assertTrue(funds.selectableOffers(A,"campaign:1",PAIR).isEmpty());
        });
        db.update("UPDATE economy_team_control SET signing=1");
        db.execute("RENAME TABLE economy_team_offer TO missing_offers");
        assertThrows(DataAccessException.class,()->locked(A,()->funds.previewAvailable(A,"payer",q.quoteId(),PLAN)));
        assertThrows(DataAccessException.class,()->locked(A,()->funds.selectableOffers(A,"campaign:1",PAIR)));
    }

    @Test void simultaneousDelegatedSelectionsCanBothHoldSharedEarningsInOppositeInputOrder() throws Exception {
        assertEquals(2,race(()->selectAndHold(A,PAIR),()->selectAndHold(B,List.of(STORY,COPY))));
        assertEquals(680,balance("wallet"));
        assertEquals(2,number("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'"));
    }

    private boolean selectAndHold(Task task,List<Member> pool) {
        return locked(task,()->{
            assertEquals(Set.copyOf(pool),funds.selectableOffers(task,"campaign:1",pool));
            var q=funds.quote(task,"payer","campaign:1",PLAN,pool,Long.MAX_VALUE);
            return funds.hold(task,"payer",q.quoteId(),PLAN).state()==State.HELD;
        });
    }

    @Test void withdrawalFencesOlderPreviewsAcrossReopeningAndRepeatableReadButNotSignedOrders() {
        var signedPreview=quote(A,PAIR,PLAN);
        var old=quote(B,PAIR,PLAN);
        publish(COPY,1,120);
        var latest=quote(B,PAIR,NEW);
        var held=hold(A,signedPreview);
        assertEquals(160,held.totalWen());
        var independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThrows(TaskBillingException.class,()->mutate(B,()->{
            assertEquals(0,number("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=0"));
            independent.executeWithoutResult(status->{
                withdraw(COPY,2);
                publish(COPY,3,101);
            });
            funds.hold(B,"payer",old.quoteId(),PLAN);
        }));
        assertThrows(TaskBillingException.class,()->hold(B,latest));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_task_charge"));
        assertEquals(held,hold(A,signedPreview));
        assertEquals(State.CAPTURED,capture(held).state());
        assertEquals(State.HELD,start(B).state());
    }

    @Test void reopenedAlternateCannotReuseAWithdrawnReplacementPreview() {
        var held=start(A);
        var next=replacement(held,List.of(COPY,ALT),NEW);
        var independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThrows(TaskBillingException.class,()->mutate(A,()->{
            assertEquals(0,number("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=0"));
            independent.executeWithoutResult(status->{
                withdraw(ALT,1);
                publish(ALT,2,59);
            });
            funds.reassign(A,"payer",1,held.allocationDigest(),next.quoteId(),NEW);
        }));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_allocation"));
        withdraw(STORY,1);
        assertEquals(State.RELEASED,locked(A,()->funds.release(A)).state());
        assertEquals(1000,balance("wallet"));
    }

    @Test void replacementInheritsExpiredWithdrawnAndRepricedSignedLines() throws InterruptedException {
        long until=System.currentTimeMillis()+2000;
        db.update("UPDATE economy_team_offer SET valid_until_ms=? WHERE slot_id='copy'",until);
        var original=quote(A,List.of(COPY,STORY,FAQ),PLAN);
        var held=hold(A,original);
        assertEquals(until,original.expiresAtMs());
        TimeUnit.MILLISECONDS.sleep(until-System.currentTimeMillis()+1);
        assertTrue(original.expiresAtMs()<=System.currentTimeMillis());
        assertFalse(locked(A,()->funds.previewAvailable(A,"payer",original.quoteId(),PLAN)));
        db.update("INSERT INTO economy_team_offer VALUES ('t','c','closed','campaign-trio:1','copy',?,'provider',1,2,'fee1',101,?,0)",
                COPY.agentId(),until);
        offer(FAQ,2,200);
        var next=replacement(held,List.of(FAQ,ALT,COPY),NEW);
        assertEquals(Long.MAX_VALUE,next.expiresAtMs());
        assertEquals(original.lines().subList(0,2),next.lines().subList(0,2));
        assertEquals(200,next.totalWen());
        assertEquals(9,next.totalFeeWen());
        var changed=reassign(held,next);
        assertEquals(held.reserveTransactionId(),changed.reserveTransactionId());
        assertEquals(2,number("SELECT COUNT(*) FROM economy_team_line x JOIN economy_team_line y"
                + " ON x.reserve_id=y.reserve_id AND x.slot_id=y.slot_id AND x.offer_id=y.offer_id AND x.account_id=y.account_id"
                + " AND x.gross_wen=y.gross_wen AND x.fee_wen=y.fee_wen AND x.net_wen=y.net_wen"
                + " WHERE x.revision_no=1 AND y.revision_no=2"));
        assertEquals(State.CAPTURED,capture(changed).state());
        assertEquals(96,balance("earn1"));
        assertEquals(38,balance("earn3"));
    }

    @Test void ordinaryQuoteCannotSubstituteSamePriceOfferAndReplacementIsBoundToItsBase() {
        var held=start(A);
        publish(COPY,1,101);
        var ordinaryNext=quote(A,List.of(COPY,ALT),NEW);
        assertThrows(TaskBillingException.class,()->reassign(held,ordinaryNext));
        var other=member("story",5);
        account("earn5","AGENT",other.ownerJiacn(),other.agentId(),other.bindingId(),"EARNINGS",0);
        offer(other,1,59);
        var stale=replacement(held,List.of(COPY,other),BATCH);
        var next=replacement(held,List.of(COPY,ALT),NEW);
        assertNotEquals(ordinaryNext.lines().getFirst().offerId(),next.lines().getFirst().offerId());
        withdraw(COPY,2);
        var second=reassign(held,next);
        assertThrows(TaskBillingException.class,()->replacement(held,List.of(COPY,other),BATCH));
        assertThrows(TaskBillingException.class,()->reassign(second,stale));
        var fresh=replacement(second,List.of(COPY,other),BATCH);
        assertEquals(3,reassign(second,fresh).allocationRevision());
        assertEquals(1,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_escrow_funding_lot"));
    }

    @Test void replacementPreviewsShareAccountsInOppositeSlotOrderAcrossTasks() throws Exception {
        var left=start(A);
        var right=start(B);
        var altCopy=new Member("copy",ALT.agentId(),ALT.ownerJiacn(),ALT.bindingId());
        var copyStory=new Member("story",COPY.agentId(),COPY.ownerJiacn(),COPY.bindingId());
        publish(altCopy,0,101);
        publish(copyStory,0,59);
        assertEquals(2,race(()->replacement(left,List.of(COPY,ALT),NEW).totalWen()==160,
                ()->locked(B,()->funds.quoteReplacement(B,"payer","campaign:1",NEW,List.of(altCopy,copyStory),
                        Long.MAX_VALUE,1,right.allocationDigest())).totalWen()==160));
        assertEquals(2,number("SELECT COUNT(*) FROM economy_transaction"));
    }

    @Test void replacementRechecksFrozenAccountsTariffLinesAndOriginalHoldAtPreviewAndSigning() {
        var held=start(A);
        var members=List.of(COPY,ALT);
        var next=replacement(held,members,NEW);
        assertThrows(TaskBillingException.class,()->replacement(held,PAIR,NEW));
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.quoteReplacement(A,"payer","campaign:1",
                NEW,members,Long.MAX_VALUE,1,NEW)));
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.quoteReplacement(A,"other","campaign:1",
                NEW,members,Long.MAX_VALUE,1,held.allocationDigest())));
        db.update("INSERT INTO economy_team_fee VALUES ('t','c','fee2',500)");
        for (String sql : List.of(
                "UPDATE economy_team_control SET fee_revision='fee2'",
                "UPDATE economy_team_fee SET fee_bps=501 WHERE fee_revision='fee1'",
                "UPDATE economy_team_line SET offer_id='altered' WHERE slot_id='copy'",
                "UPDATE economy_team_line SET account_id='earn4' WHERE slot_id='copy'",
                "UPDATE economy_team_eligibility SET account_id='redirected' WHERE account_id='earn1'",
                "UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE account_id='wallet'",
                "UPDATE economy_account SET status='FROZEN' WHERE account_id='earn1'",
                "UPDATE economy_account SET status='FROZEN' WHERE account_id='earn4'",
                "UPDATE economy_task_charge SET quote_id='tq_team_other'",
                "UPDATE economy_task_charge SET escrow_version=2",
                "UPDATE economy_escrow SET version=2",
                "UPDATE economy_account SET balance_wen=159 WHERE purpose='ESCROW'")) {
            assertThrows(TaskBillingException.class,()->mutate(A,()->{
                assertEquals(1,db.update(sql));
                funds.quoteReplacement(A,"payer","campaign:1",NEW,members,Long.MAX_VALUE,1,held.allocationDigest());
            }),sql);
            assertThrows(TaskBillingException.class,()->mutate(A,()->{
                assertEquals(1,db.update(sql));
                funds.reassign(A,"payer",1,held.allocationDigest(),next.quoteId(),NEW);
            }),sql);
        }
        assertEquals(2,number("SELECT COUNT(*) FROM economy_task_quote"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_allocation"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(840,balance("wallet"));
    }

    private TeamEarnings.Provider beneficiary(Member member) {
        return new TeamEarnings.Provider(member.ownerJiacn(),member.agentId(),member.bindingId());
    }
    private List<Long> credits(Member member) {
        var page=tx.execute(st->earnings.posted(A.scope(),beneficiary(member),null,10));
        assertNull(page.nextCursor());
        for (var credit:page.rows()) {
            assertEquals("POSTED",credit.status());
            assertTrue(credit.postedAt()>0);
        }
        return page.rows().stream().map(TeamEarnings.Credit::netWen).toList();
    }

    @Test void postedCreditsPageOnlyCommittedNetAmountsOnTheFrozenBinding() {
        var provider=beneficiary(COPY);
        assertThrows(IllegalTransactionStateException.class,()->earnings.posted(A.scope(),provider,null,10));
        for (var scope:List.of(new EconomyScope("T","c"),new EconomyScope("t","C")))
            assertThrows(EconomyPostingException.class,()->tx.execute(st->earnings.posted(scope,provider,null,10)));
        for (int limit:List.of(0,101))
            assertThrows(TaskBillingException.class,()->tx.execute(st->earnings.posted(A.scope(),provider,null,limit)));
        var first=start(A);
        assertTrue(credits(COPY).isEmpty());
        var paid=capture(first);
        assertEquals(paid,capture(first));
        offer(COPY,2,120);
        var second=start(B);
        assertEquals(List.of(96L),credits(COPY));
        locked(B,()->funds.captureSplit(B,second.allocationRevision(),second.allocationDigest(),"delivery-b",1,BATCH));
        assertEquals(List.of(114L,96L),credits(COPY));
        var page=tx.execute(st->earnings.posted(A.scope(),provider,null,1));
        assertEquals(114,page.rows().getFirst().netWen());
        assertNotNull(page.nextCursor());
        var tail=tx.execute(st->earnings.posted(A.scope(),provider,page.nextCursor(),1));
        assertEquals(96,tail.rows().getFirst().netWen());
        assertNull(tail.nextCursor());
        var successor=new Member(COPY.slot(),COPY.agentId(),"successor",9);
        assertTrue(credits(new Member(COPY.slot(),COPY.agentId(),"other",1)).isEmpty());
        assertTrue(credits(new Member(COPY.slot(),COPY.agentId(),"provider",9)).isEmpty());
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET owner_jiacn='successor',binding_id=9 WHERE account_id='earn1'"));
        assertTrue(credits(COPY).isEmpty());
        assertTrue(credits(successor).isEmpty());
        assertEquals(List.of(57L,57L),credits(STORY));
    }

    @Test void postedCreditsRequireMatchingSlotJournalAndAllocation() {
        capture(start(A));
        assertEquals(List.of(96L),credits(COPY));
        assertEquals(1,db.update("UPDATE economy_team_terminal SET journal_json=JSON_SET(journal_json,'$[0].slot','story')"));
        assertTrue(credits(COPY).isEmpty());
        assertEquals(List.of(57L),credits(STORY));
        assertEquals(1,db.update("UPDATE economy_team_terminal SET allocation_digest=?",NEW));
        assertTrue(credits(STORY).isEmpty());
    }

    @Test void postedCreditsRequireTheSameFinalReceiptAndEscrowDebit() {
        var paid=capture(start(A));
        assertEquals(paid.terminalTransactionId(),db.queryForObject(
                "SELECT transaction_id FROM economy_transaction WHERE business_type='CAPTURE_FEE'",String.class));
        // Keep the original funding lot and both posted legs immutable. Vary only the
        // charge / escrow projection, rolling back each mismatch independently.
        for (var fault:List.of(
                List.of("UPDATE economy_task_charge SET terminal_transaction_id=reserve_transaction_id"),
                List.of("UPDATE economy_task_charge SET amount_wen=159"),
                List.of("UPDATE economy_task_charge SET escrow_version=1"),
                List.of("UPDATE economy_escrow SET payer_account_id='other'"),
                List.of("UPDATE economy_escrow SET escrow_account_id='other'"),
                List.of("UPDATE economy_task_charge SET amount_wen=159",
                        "UPDATE economy_escrow SET gross_wen=159,captured_wen=159"),
                List.of("UPDATE economy_escrow SET captured_wen=159,refunded_wen=1"))) {
            tx.executeWithoutResult(status->{
                for (String sql:fault) assertEquals(1,db.update(sql));
                assertTrue(credits(COPY).isEmpty(),fault::toString);
                assertTrue(credits(STORY).isEmpty(),fault::toString);
                status.setRollbackOnly();
            });
        }
        assertEquals(List.of(96L),credits(COPY));
        assertEquals(List.of(57L),credits(STORY));
    }

    @Test void zeroFeeLastPayoutIsAlsoTheTerminalWithoutHidingEarlierCredits() {
        assertEquals(1,db.update("UPDATE economy_team_fee SET fee_bps=0"));
        var paid=capture(start(A));
        assertEquals(paid.terminalTransactionId(),db.queryForObject(
                "SELECT transaction_id FROM economy_entry WHERE account_id='earn2'",String.class));
        assertEquals(List.of(101L),credits(COPY));
        assertEquals(List.of(59L),credits(STORY));
    }

    @Test void onePayerTwoExternalProvidersOnlyReservationAndRefundReachAvailableLedger() {
        var partner=new Member("story","agt_"+"5".repeat(32),"partner",5);
        account("earn5","AGENT",partner.ownerJiacn(),partner.agentId(),partner.bindingId(),"EARNINGS",0);
        offer(partner,1,59);
        var team=List.of(COPY,partner);
        var wallet=new EconomyWalletService(ledger,command->{throw new AssertionError("Unexpected issuance");},
                new org.springframework.mock.env.MockEnvironment(),gate);
        var a=quote(A,team,PLAN);
        var b=quote(B,team,NEW);
        assertWallet(wallet,1000,0);
        assertTrue(wallet.ledger(A.scope(),"payer",null,10).rows().isEmpty());
        var first=hold(A,a);
        var second=hold(B,b);
        assertWallet(wallet,680,320);
        var paid=capture(first);
        assertEquals(State.CAPTURED,paid.state());
        assertEquals(paid,capture(first));
        assertWallet(wallet,680,160);
        var refund=locked(B,()->funds.release(B));
        assertEquals(State.RELEASED,refund.state());
        assertEquals(refund,locked(B,()->funds.release(B)));
        assertWallet(wallet,840,0);
        assertEquals(96,balance("earn1"));
        assertEquals(57,balance("earn5"));
        assertEquals(List.of(96L),credits(COPY));
        assertEquals(List.of(57L),credits(partner));
        assertTrue(credits(new Member(partner.slot(),partner.agentId(),COPY.ownerJiacn(),partner.bindingId())).isEmpty());
        assertEquals(7,number("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'"));
        var page=wallet.ledger(A.scope(),"payer",null,2);
        assertNotNull(page.nextCursor());
        var tail=wallet.ledger(A.scope(),"payer",page.nextCursor(),2);
        assertNull(tail.nextCursor());
        var rows=new ArrayList<>(page.rows());
        rows.addAll(tail.rows());
        assertEquals(List.of(refund.terminalTransactionId(),second.reserveTransactionId(),first.reserveTransactionId()),
                rows.stream().map(row->row.getTransactionId()).toList());
        assertEquals(List.of("REFUND_BOUNTY","RESERVE_BOUNTY","RESERVE_BOUNTY"),rows.stream().map(row->row.getBusinessType()).toList());
        assertEquals(List.of(160L,-160L,-160L),rows.stream().map(row->row.getSignedAmountWen()).toList());
        for(var member:team) {
            assertTrue(wallet.ledger(A.scope(),member.ownerJiacn(),null,10).rows().isEmpty());
            assertTrue(wallet.ledger(A.scope(),member.agentId(),null,10).rows().isEmpty());
        }
    }

    private void assertWallet(EconomyWalletService wallet,long available,long held) {
        var snapshot=wallet.wallet(A.scope(),"payer");
        assertEquals(available,snapshot.availableWen());
        assertEquals(held,snapshot.heldWen());
    }

    @Test void oneChargeSeparateSameProviderEarningsAndFrozenFee() {
        assertThrows(IllegalTransactionStateException.class,()->funds.release(A));
        var q=quote(A,PAIR,PLAN);
        assertEquals(160,q.totalWen());
        assertEquals(7,q.totalFeeWen());
        offer(COPY,2,120);
        assertEquals(179,quote(A,PAIR,PLAN).totalWen());
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.hold(A,"wrong",q.quoteId(),PLAN)));
        var held=hold(A,q);
        assertEquals(held,hold(A,q));
        assertEquals(840,balance("wallet"));
        assertThrows(TaskBillingException.class,()->locked(A,()->ordinary.capture(A)));
        assertThrows(TaskBillingException.class,()->locked(A,()->ordinary.release(A,true)));
        db.update("INSERT INTO economy_team_fee VALUES ('t','c','fee2',900)");
        db.update("UPDATE economy_team_control SET fee_revision='fee2',signing=0,dispatching=0");
        var captured=capture(held);
        assertEquals(State.CAPTURED,captured.state());
        assertEquals(captured,capture(held));
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.captureSplit(A,1,held.allocationDigest(),"other",1,BATCH)));
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.release(A)));
        assertEquals(96,balance("earn1"));
        assertEquals(57,balance("earn2"));
        assertEquals(7,number("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'"));
        assertEquals(List.of(96L),credits(COPY));
        assertEquals(List.of(57L),credits(STORY));
        assertEquals(4,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction WHERE business_type='CAPTURE_TASK'"));
        assertEquals(0,number("SELECT SUM(signed_amount_wen) FROM economy_entry"));
    }

    @Test void trioAndSamePriceReplacementNeverReholdOrPayOldTarget() {
        var q=quote(A,List.of(COPY,STORY,FAQ),PLAN);
        assertEquals(200,q.totalWen());
        assertEquals(9,q.totalFeeWen());
        var held=hold(A,q);
        var next=replacement(held,List.of(COPY,ALT,FAQ),NEW);
        offer(ALT,2,58);
        var changed=replacement(held,List.of(COPY,ALT,FAQ),NEW);
        assertEquals(199,changed.totalWen());
        assertThrows(TaskBillingException.class,()->reassign(held,changed));
        offer(ALT,3,60);
        var higher=replacement(held,List.of(COPY,ALT,FAQ),NEW);
        assertEquals(201,higher.totalWen());
        assertThrows(TaskBillingException.class,()->reassign(held,higher));
        Supplier<Receipt> swap=()->locked(A,()->funds.reassign(A,"payer",1,held.allocationDigest(),next.quoteId(),NEW));
        var second=swap.get();
        assertEquals(second,swap.get());
        assertEquals(held.reserveTransactionId(),second.reserveTransactionId());
        assertEquals(2,second.allocationRevision());
        assertThrows(TaskBillingException.class,()->capture(held));
        capture(second);
        assertEquals(800,balance("wallet"));
        assertEquals(96,balance("earn1"));
        assertEquals(0,balance("earn2"));
        assertEquals(38,balance("earn3"));
        assertEquals(57,balance("earn4"));
        assertTrue(credits(STORY).isEmpty());
        assertEquals(List.of(57L),credits(ALT));
        assertEquals(List.of(96L),credits(COPY));
        assertEquals(9,number("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'"));
        assertEquals(6,number("SELECT COUNT(*) FROM economy_team_line"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_escrow_funding_lot"));
    }

    @Test void secondLineIdempotencyCollisionRollsBackTaskWalletAndEarlierPost() {
        var held=start(A);
        List<String> keys=new ArrayList<>();
        funds=billing(cmd->{
            if (cmd.journalType()==EconomyJournalType.PAY_AGENT) {
                keys.add(cmd.idempotencyKey());
                if (keys.size()==2) {
                    assertEquals(96,balance("earn1"));
                    cmd=new EconomyPostingCommand(cmd.scope(),cmd.principal(),keys.getFirst(),cmd.requestHash(),
                            cmd.journalType(),cmd.businessId(),cmd.lines(),cmd.escrowFunding(),cmd.escrowSettlement());
                }
            }
            return posting.post(cmd);
        });
        var collision=assertThrows(EconomyPostingException.class,()->mutate(A,()->{
            db.update("UPDATE test_root SET closed=1 WHERE id='task1'");
            funds.captureSplit(A,1,held.allocationDigest(),"delivery",1,BATCH);
        }));
        assertEquals(EconomyPostingException.Reason.IDEMPOTENCY_CONFLICT,collision.reason());
        assertEquals(2,new HashSet<>(keys).size());
        assertEquals(0,number("SELECT SUM(closed) FROM test_root"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(0,balance("earn1"));
        assertEquals(0,balance("earn2"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_terminal"));
        assertTrue(credits(COPY).isEmpty());
        assertTrue(credits(STORY).isEmpty());
        funds=billing(posting);
        assertEquals(State.CAPTURED,capture(held).state());
        assertEquals(List.of(96L),credits(COPY));
    }

    @Test void controlsAndFrozenIdentityFailClosedButDoNotStrandRefunds() {
        db.update("UPDATE economy_team_control SET signing=0");
        assertThrows(TaskBillingException.class,()->quote(A,PAIR,PLAN));
        db.update("UPDATE economy_team_control SET signing=1");
        var q=quote(A,PAIR,PLAN);
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE account_id='wallet'"));
        assertEquals(TaskBillingException.Reason.CHARGE_CONFLICT,assertThrows(TaskBillingException.class,()->hold(A,q)).reason());
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_charge"));
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET funds_class='SYNTHETIC_UNRESTRICTED' WHERE account_id='wallet'"));
        var held=hold(A,q);
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET binding_id=99 WHERE account_id='earn2'"));
        assertCaptureRejectedWithoutSettlement(held,TaskBillingException.Reason.CHARGE_CONFLICT);
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET binding_id=2 WHERE account_id='earn2'"));
        assertEquals(1,db.update("UPDATE economy_account SET account_id='new' WHERE account_id='earn2'"));
        assertCaptureRejectedWithoutSettlement(held,TaskBillingException.Reason.CHARGE_CONFLICT);
        assertEquals(0,balance("new"));
        assertIdempotentRefund(held);
    }

    @Test void payerRestrictedOnlyAfterHoldCannotSettleAndRefundPreservesRestriction() {
        var held=start(A);
        assertEquals(State.HELD,held.state());
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED'"
                + " WHERE owner_type='USER' AND owner_id='payer' AND account_id='wallet' AND funds_class='SYNTHETIC_UNRESTRICTED'"));
        assertCaptureRejectedWithoutSettlement(held,TaskBillingException.Reason.CHARGE_CONFLICT);
        assertEquals(0,balance("earn2"));
        assertWalletRestricted();
        assertIdempotentRefund(held);
        assertWalletRestricted();
    }

    private void assertWalletRestricted() {
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_eligibility WHERE owner_type='USER' AND owner_id='payer'"
                + " AND account_id='wallet' AND funds_class='RESTRICTED'"));
    }

    @Test void validNewEarningsAccountCannotRedirectSignedSplit() {
        var held=start(A);
        // One WEN earnings account per agent: rotate both live IDs, leaving the signed line untouched.
        assertEquals(1,db.update("UPDATE economy_account SET account_id='new' WHERE account_id='earn2'"));
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET account_id='new' WHERE account_id='earn2'"));
        assertEquals(Set.copyOf(PAIR),available(PAIR));
        assertCaptureRejectedWithoutSettlement(held,TaskBillingException.Reason.QUOTE_BINDING_CHANGED);
        assertEquals(0,balance("new"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_line WHERE slot_id='story' AND account_id='earn2'"));
        assertEquals(1,db.update("UPDATE economy_account SET account_id='earn2' WHERE account_id='new'"));
        assertEquals(1,db.update("UPDATE economy_team_eligibility SET account_id='earn2' WHERE account_id='new'"));
        assertEquals(State.CAPTURED,capture(held).state());
        assertEquals(57,balance("earn2"));
    }

    private void assertCaptureRejectedWithoutSettlement(Receipt held,TaskBillingException.Reason reason) {
        assertEquals(reason,assertThrows(TaskBillingException.class,()->capture(held)).reason());
        assertEquals(1,number("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD' AND terminal_transaction_id IS NULL"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_terminal"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(2,number("SELECT COUNT(*) FROM economy_entry"));
        assertEquals(840,balance("wallet"));
        assertEquals(160,number("SELECT balance_wen FROM economy_account WHERE purpose='ESCROW'"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_escrow WHERE status='ACTIVE' AND captured_wen=0 AND refunded_wen=0"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_account WHERE purpose IN ('EARNINGS','PLATFORM_FEE') AND balance_wen<>0"));
    }

    private void assertIdempotentRefund(Receipt held) {
        var result=locked(A,()->funds.release(A));
        assertEquals(State.RELEASED,result.state());
        assertEquals(result,locked(A,()->funds.release(A)));
        assertEquals(1000,balance("wallet"));
        assertEquals(TaskBillingException.Reason.CHARGE_CONFLICT,assertThrows(TaskBillingException.class,()->capture(held)).reason());
        assertEquals(2,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(4,number("SELECT COUNT(*) FROM economy_entry"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_terminal WHERE outcome='RELEASED'"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_escrow WHERE status='REFUNDED' AND captured_wen=0 AND refunded_wen=160"));
    }

    private int race(Supplier<Boolean> left,Supplier<Boolean> right) throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var barrier=new CyclicBarrier(2);
            List<Future<Integer>> results=new ArrayList<>();
            for (var call : List.of(left,right)) results.add(pool.submit(()->{
                barrier.await(10,TimeUnit.SECONDS);
                try { return call.get() ? 1 : 0; }
                catch (TaskBillingException loser) { return 0; }
            }));
            return results.getFirst().get(30,TimeUnit.SECONDS)+results.getLast().get(30,TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    @Test void captureAndReleaseHaveOneWinner() throws Exception {
        var held=start(A);
        assertEquals(1,race(()->capture(held).state()==State.CAPTURED,()->locked(A,()->funds.release(A)).state()==State.RELEASED));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_terminal"));
        assertEquals(160,number("SELECT captured_wen+refunded_wen FROM economy_escrow"));
        assertEquals(0,number("SELECT balance_wen FROM economy_account WHERE purpose='ESCROW'"));
        assertEquals(1000,number("SELECT SUM(balance_wen) FROM economy_account"));
    }

    @Test void headroomDistinguishesUnavailableHoldAndDispatchFromActualLimits() {
        assertEquals(Usage.Headroom.UNAVAILABLE,locked(A,()->usage.headroom(A,false,6)));
        start(A); start(B);
        db.update("UPDATE economy_team_control SET dispatching=0");
        assertEquals(Usage.Headroom.UNAVAILABLE,locked(A,()->usage.headroom(A,false,6)));
        db.update("UPDATE economy_team_control SET dispatching=1,call_micros=5");
        assertEquals(Usage.Headroom.EXCEEDED,locked(A,()->usage.headroom(A,false,6)));
        db.update("UPDATE economy_team_control SET call_micros=10");
        assertEquals(Usage.Headroom.AVAILABLE,locked(A,()->usage.headroom(A,false,6)));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_usage"));
        mutate(A,()->usage.reserve(A,"draft",false,6));
        assertEquals(Usage.Headroom.EXCEEDED,locked(B,()->usage.headroom(B,false,1)));
        assertEquals(Usage.Headroom.AVAILABLE,locked(A,()->usage.headroom(A,true,4)));
        db.update("UPDATE economy_team_control SET daily_micros=100");
        assertEquals(Usage.Headroom.EXCEEDED,locked(A,()->usage.headroom(A,false,1)));
        assertEquals(Usage.Headroom.AVAILABLE,locked(B,()->usage.headroom(B,false,1)));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage"));
    }

    @Test void oneWinnerAcrossTasksAndOneConsumerEvenWithConcurrentPrechecks() throws Exception {
        start(A);
        start(B);
        for (Task task : List.of(A,B)) assertTrue(locked(task,()->usage.available(task,false,6)));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_day"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_usage"));
        assertEquals(1,race(()->{mutate(A,()->usage.reserve(A,"left",false,6));return true;},
                ()->{mutate(B,()->usage.reserve(B,"right",false,6));return true;}));
        String id=db.queryForObject("SELECT execution_id FROM economy_team_usage",String.class);
        var winner="left".equals(id) ? A : B;
        mutate(winner,()->usage.reserve(winner,id,false,6));
        assertThrows(TaskBillingException.class,()->mutate(winner,()->usage.reserve(winner,id,true,6)));
        Supplier<Boolean> consume=()->locked(winner,()->usage.consume(winner,id));
        assertEquals(1,race(consume,consume));
        assertFalse(locked(winner,()->usage.available(winner,false,1)));
        assertTrue(locked(winner,()->usage.available(winner,true,4)));
        mutate(winner,()->usage.reserve(winner,"merge",true,4));
        assertEquals(10,number("SELECT pending_micros FROM economy_team_day"));
        mutate(winner,()->usage.reconcile(winner,"merge",0,true));
        assertFalse(locked(winner,()->usage.consume(winner,"merge")));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day"));
        assertThrows(TaskBillingException.class,()->mutate(winner,()->usage.reconcile(winner,id,0,true)));
    }

    @Test void simulationCannotBeUpgradedByReserveReplayOrBilledBeforeOrAfterStaging() {
        start(A);
        var simulation=(Usage)proxy(new TeamUsageService(db,gate));
        var switched=(Usage)proxy(new TeamUsageService(db,gate,true));
        long journals=number("SELECT COUNT(*) FROM economy_transaction");
        mutate(A,()->simulation.reserve(A,"free",false,6));
        mutate(A,()->switched.reserve(A,"free",false,6));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_required"));
        assertTrue(locked(A,()->switched.consume(A,"free")));
        assertThrows(TaskBillingException.class,()->bill(A,"free","call",PLAN,1));
        assertThrows(TaskBillingException.class,()->mutate(A,()->simulation.reconcile(A,"free",1,false)));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day"));
        mutate(A,()->switched.staged(A,"free"));
        mutate(A,()->simulation.staged(A,"free"));
        mutate(A,()->simulation.reconcile(A,"free",0,false));
        assertThrows(TaskBillingException.class,()->bill(A,"free","call",PLAN,1));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage WHERE state='SETTLED' AND actual_micros=0"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(0,number("SELECT pending_micros+spent_micros FROM economy_team_day"));
        assertEquals(journals,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(840,balance("wallet"));
    }

    @Test void receiptModeRollsBackWithReserveAndCannotBeDowngradedOrSettledByLegacyCalls() throws Exception {
        start(A);
        var metered=(Usage)proxy(new TeamUsageService(db,gate,true));
        assertThrows(IllegalStateException.class,()->mutate(A,()->{
            metered.reserve(A,"metered",false,6);
            throw new IllegalStateException("rollback reservation");
        }));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_required"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_usage"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_day"));
        mutate(A,()->metered.reserve(A,"metered",false,6));
        mutate(A,()->usage.reserve(A,"metered",false,6));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_meter_required"));
        assertTrue(locked(A,()->usage.consume(A,"metered")));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"metered",0,true)));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"metered",0,false)));
        assertThrows(TaskBillingException.class,()->mutate(A,()->metered.reconcile(A,"metered",5,false)));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(2,race(()->{mutate(A,()->usage.staged(A,"metered"));return true;},
                ()->bill(A,"metered","call",PLAN,5)==Result.APPLIED));
        mutate(A,()->metered.staged(A,"metered"));
        assertEquals(Result.REPLAYED,bill(A,"metered","call",PLAN,5));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"metered",5,false)));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"metered",0,false)));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(5,number("SELECT spent_micros FROM economy_team_day"));
        assertEquals(840,balance("wallet"));
    }

    @Test void stagedFirstStaysPendingAcrossUtcMidnightAndCancellationLateOverrunTripsScopeOnce() {
        start(A);
        start(B);
        usage=meteredOn("2026-12-27");
        mutate(A,()->usage.reserve(A,"working",false,6));
        assertTrue(locked(A,()->usage.consume(A,"working")));
        mutate(A,()->usage.staged(A,"working"));
        usage=usageOn("2026-12-28");
        mutate(A,()->usage.staged(A,"working"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL"));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"working",0,false)));
        assertFalse(locked(A,()->usage.available(A,false,1)));
        assertTrue(locked(B,()->usage.available(B,false,6)));
        locked(A,()->funds.release(A));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        mutate(B,()->usage.reserve(B,"tomorrow",false,6));
        assertEquals(Result.APPLIED,bill(A,"working","call",PLAN,14));
        assertEquals(Result.REPLAYED,bill(A,"working","call",PLAN,14));
        assertThrows(TaskBillingException.class,()->bill(A,"working","call",PLAN,7));
        assertEquals(14,number("SELECT spent_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-28'"));
        assertFalse(locked(B,()->usage.consume(B,"tomorrow")));
        assertFalse(locked(B,()->usage.available(B,true,4)));
        assertEquals(Usage.Headroom.UNAVAILABLE,locked(B,()->usage.headroom(B,true,4)));
        assertThrows(TaskBillingException.class,()->mutate(B,()->usage.reserve(B,"new",true,4)));
        assertEquals(840,balance("wallet"));
    }

    private Result bill(Task task,String execution,String call,String evidence,long micros) {
        return locked(task,()->meter.reconcile(task,execution,call,evidence,micros));
    }

    @Test void lateTrustedBillAfterReleaseCommitsOnceOnOriginalDayWithoutTouchingWen() {
        start(A);
        usage=meteredOn("2026-12-27");
        mutate(A,()->usage.reserve(A,"working",false,6));
        assertTrue(locked(A,()->usage.consume(A,"working")));
        var released=locked(A,()->funds.release(A));
        assertEquals(State.RELEASED,released.state());
        assertEquals(1000,balance("wallet"));
        usage=usageOn("2026-12-28");
        start(B);
        mutate(B,()->usage.reserve(B,"tomorrow",false,6));
        long journals=number("SELECT COUNT(*) FROM economy_transaction");
        db.update("UPDATE economy_team_control SET signing=0,dispatching=0");
        assertThrows(IllegalStateException.class,()->mutate(A,()->{
            assertEquals(Result.APPLIED,meter.reconcile(A,"working","call1",BATCH,14));
            throw new IllegalStateException("rollback caller");
        }));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(0,number("SELECT tripped FROM economy_team_control"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL"));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(Result.APPLIED,bill(A,"working","call1",BATCH,14));
        for (int i=0;i<2;i++) mutate(A,()->usage.staged(A,"working"));
        assertEquals(Result.REPLAYED,bill(A,"working","call1",BATCH,14));
        assertThrows(TaskBillingException.class,()->bill(A,"working","call1",BATCH,13));
        assertThrows(TaskBillingException.class,()->bill(A,"working","call1",NEW,14));
        assertThrows(TaskBillingException.class,()->bill(A,"working","call2",BATCH,14));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(1,number("SELECT tripped FROM economy_team_control"));
        assertEquals(14,number("SELECT spent_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-28'"));
        assertEquals(released,locked(A,()->funds.release(A)));
        assertEquals(journals,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(840,balance("wallet")); // Only B is held.
    }

    @Test void oneCallAndOneReceiptCannotSettleTwoExecutions() throws Exception {
        start(A);
        start(B);
        usage=meteredOn("2026-12-27");
        for (var task : List.of(A,B)) {
            String execution="exec-"+task.taskId();
            mutate(task,()->usage.reserve(task,execution,false,3));
            assertTrue(locked(task,()->usage.consume(task,execution)));
        }
        assertEquals(1,race(()->bill(A,"exec-"+A.taskId(),"shared",PLAN,2)==Result.APPLIED,
                ()->bill(B,"exec-"+B.taskId(),"shared",NEW,2)==Result.APPLIED));
        var winner=A.taskId().equals(db.queryForObject("SELECT task_id FROM economy_team_meter_receipt",String.class)) ? A : B;
        var other=winner==A ? B : A;
        String evidence=winner==A ? PLAN : NEW;
        assertEquals(Result.REPLAYED,bill(winner,"exec-"+winner.taskId(),"shared",evidence,2));
        assertThrows(TaskBillingException.class,()->bill(other,"exec-"+other.taskId(),"shared",BATCH,2));
        assertThrows(TaskBillingException.class,()->bill(other,"exec-"+other.taskId(),"distinct",evidence,2));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL"));
        assertEquals(3,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(Result.APPLIED,bill(other,"exec-"+other.taskId(),"distinct",BATCH,2));
        assertEquals(4,number("SELECT spent_micros FROM economy_team_day"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day"));
    }

    @Test void trustedMeterRejectsWrongDomainUnconsumedVoidedAndUnknown() {
        start(A);
        var metered=meteredOn("2026-12-27");
        mutate(A,()->metered.reserve(A,"unused",false,3));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.staged(A,"unused")));
        assertThrows(TaskBillingException.class,()->bill(A,"unused","call",BATCH,1));
        for (int i=0;i<2;i++) mutate(A,()->usage.reconcile(A,"unused",0,true));
        assertFalse(locked(A,()->metered.consume(A,"unused")));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.staged(A,"unused")));
        assertThrows(TaskBillingException.class,()->bill(A,"unused","call",BATCH,1));
        assertEquals(0,number("SELECT pending_micros+spent_micros FROM economy_team_day"));
        mutate(A,()->metered.reserve(A,"used",false,3));
        assertTrue(locked(A,()->usage.consume(A,"used")));
        assertThrows(TaskBillingException.class,()->mutate(B,()->usage.staged(B,"used")));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.staged(A,"missing")));
        assertThrows(IllegalTransactionStateException.class,()->meter.reconcile(A,"used","call",BATCH,1));
        var read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        assertThrows(IllegalStateException.class,()->read.execute(status->meter.reconcile(A,"used","call",BATCH,1)));
        var outside=new Task(new EconomyScope("t","C"),A.ownerJiacn(),A.taskId());
        assertThrows(EconomyPostingException.class,()->bill(outside,"used","call",BATCH,1));
        var wrongOwner=new Task(A.scope(),"other",A.taskId());
        assertThrows(TaskBillingException.class,()->bill(wrongOwner,"used","call",BATCH,1));
        assertThrows(TaskBillingException.class,()->bill(B,"used","call",BATCH,1));
        assertThrows(TaskBillingException.class,()->bill(A,"missing","call",BATCH,1));
        assertThrows(TaskBillingException.class,()->bill(A,"used"," ",BATCH,1));
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",null,1));
        assertThrows(TaskBillingException.class,()->bill(A,"used","call","not-a-receipt",1));
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",BATCH,0));
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",BATCH,-1));
        db.update("UPDATE economy_team_control SET synthetic_only=0");
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",BATCH,1));
        db.update("UPDATE economy_team_control SET synthetic_only=1");
        assertEquals(3,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(0,number("SELECT spent_micros FROM economy_team_day"));
    }

    @Test void stagedRejectsMeteredSettlementWithoutMatchingReceipt() {
        start(A);
        var metered=meteredOn("2026-12-27");
        mutate(A,()->metered.reserve(A,"used",false,3));
        assertTrue(locked(A,()->usage.consume(A,"used")));
        db.update("UPDATE economy_team_usage SET state='SETTLED',actual_micros=1");
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.staged(A,"used")));
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",BATCH,1));
        db.update("INSERT INTO economy_team_meter_receipt VALUES ('t','c','buyer','task1','used','call',?,2)",BATCH);
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.staged(A,"used")));
        assertEquals(3,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(0,number("SELECT spent_micros FROM economy_team_day"));
    }

    @Test void legacyTrustedReceiptSurvivesUpgradeAndRepeatedInitializationWithoutRebilling() {
        start(A);
        var metered=meteredOn("2026-12-27");
        mutate(A,()->metered.reserve(A,"old",false,3));
        assertTrue(locked(A,()->metered.consume(A,"old")));
        String call="\u00a0old call\u2007"; // Valid under Java strip, including the non-breaking spaces.
        assertEquals(Result.APPLIED,bill(A,"old",call,PLAN,5)); // Actual may exceed the reservation.
        long journals=number("SELECT COUNT(*) FROM economy_transaction");
        db.execute("DROP TABLE economy_team_meter_required"); // Pre-mode schema, original receipt retained.
        db.update("UPDATE economy_team_control SET signing=0,dispatching=0");
        for (int i=0;i<2;i++) {
            applyTeamSchema();
            assertEquals(1,number("SELECT COUNT(*) FROM economy_team_meter_required"));
            assertEquals(Result.REPLAYED,bill(A,"old",call,PLAN,5));
            mutate(A,()->usage.staged(A,"old"));
            assertThrows(TaskBillingException.class,()->bill(A,"old","other",PLAN,5));
            assertThrows(TaskBillingException.class,()->bill(A,"old",call,NEW,5));
            assertThrows(TaskBillingException.class,()->bill(A,"old",call,PLAN,4));
        }
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(5,number("SELECT spent_micros FROM economy_team_day"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day"));
        assertEquals(1,number("SELECT tripped FROM economy_team_control"));
        assertEquals(journals,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(840,balance("wallet"));
    }

    @Test void legacyBackfillRequiresExactSettledEvidenceEvenWhenMarkerTableAlreadyExists() {
        db.update("""
                INSERT INTO economy_team_usage VALUES
                ('t','c','buyer','task1','old',1,0,'2026-12-27',3,'SETTLED',2),
                ('T','c','buyer','task1','old',1,0,'2026-12-27',3,'SETTLED',2),
                ('t','C','buyer','task1','old',1,0,'2026-12-27',3,'SETTLED',2),
                ('t','c','buyer','task1','missing',1,0,'2026-12-27',3,'SETTLED',2),
                ('t','c','buyer','task1','free',1,0,'2026-12-27',3,'SETTLED',0),
                ('t','c','buyer','task1','pending',1,0,'2026-12-27',3,'STARTED',NULL),
                ('t','c','buyer','task1','active',1,0,'2026-12-27',3,'RESERVED',NULL)
                """);
        db.update("INSERT INTO economy_team_meter_required VALUES ('t','c','active')");
        db.update("INSERT INTO economy_team_meter_receipt VALUES ('t','c','buyer','task1','old','call',?,2)",PLAN);
        record InvalidReceipt(String id,String owner,String task,String state,long actual,String call,String digest) {}
        var rejected=List.of(
                new InvalidReceipt("owner","Buyer","task1","SETTLED",2,"c1","1".repeat(64)),
                new InvalidReceipt("task","buyer","task2","SETTLED",2,"c2","2".repeat(64)),
                new InvalidReceipt("amount","buyer","task1","SETTLED",3,"c3","3".repeat(64)),
                new InvalidReceipt("unsettled","buyer","task1","STARTED",2,"c4","4".repeat(64)),
                new InvalidReceipt("zero","buyer","task1","SETTLED",0,"c5","5".repeat(64)),
                new InvalidReceipt("blank","buyer","task1","SETTLED",2," ","6".repeat(64)),
                new InvalidReceipt("control","buyer","task1","SETTLED",2,"c\t7","7".repeat(64)),
                new InvalidReceipt("padded","buyer","task1","SETTLED",2," call","8".repeat(64)),
                new InvalidReceipt("long","buyer","task1","SETTLED",2,"🚀".repeat(51),"9".repeat(64)),
                new InvalidReceipt("digest","buyer","task1","SETTLED",2,"c8","A".repeat(64)),
                new InvalidReceipt("short","buyer","task1","SETTLED",2,"c9","abc"));
        for (var row : rejected) {
            db.update("INSERT INTO economy_team_usage VALUES ('t','c','buyer','task1',?,1,0,'2026-12-27',3,?,?)",
                    row.id(),row.state(),row.actual());
            db.update("INSERT INTO economy_team_meter_receipt VALUES ('t','c',?,?,?,?,?,2)",
                    row.owner(),row.task(),row.id(),row.call(),row.digest());
        }
        db.update("DELETE FROM economy_team_control"); // The schema can be applied before policy seeding.
        applyTeamSchema();
        applyTeamSchema();
        assertEquals(List.of("active","old"),db.queryForList(
                "SELECT execution_id FROM economy_team_meter_required ORDER BY execution_id",String.class));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_control"));
        assertEquals(1+rejected.size(),number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
    }

    @Test void legacySyntheticPositiveSettlementCannotBecomeATrustedBill() {
        start(A);
        mutate(A,()->usage.reserve(A,"used",false,3));
        assertTrue(locked(A,()->usage.consume(A,"used")));
        db.update("UPDATE economy_team_usage SET state='SETTLED',actual_micros=1");
        db.update("UPDATE economy_team_day SET pending_micros=0,spent_micros=1");
        assertThrows(TaskBillingException.class,()->bill(A,"used","call",BATCH,1));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_team_meter_receipt"));
        assertEquals(1,number("SELECT spent_micros FROM economy_team_day"));
    }
}
