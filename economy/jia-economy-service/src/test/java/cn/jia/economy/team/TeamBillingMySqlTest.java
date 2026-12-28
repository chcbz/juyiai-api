package cn.jia.economy.team;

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
import cn.jia.economy.task.TeamBilling.*;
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
    private TeamOfferPublication offers;
    private Usage usage;

    @BeforeEach void setup() throws Exception {
        db=database();
        var source=Objects.requireNonNull(db.getDataSource());
        new EconomySchemaInitializer(db).afterPropertiesSet();
        var ddl=new ResourceDatabasePopulator(new ClassPathResource("db/economy-team-v2.sql"));
        ddl.execute(source);
        ddl.execute(source);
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
        offers=(TeamOfferPublication)proxy(new TeamOfferPublicationService(db,gate));
        ordinary=new TaskBillingServiceImpl(session.getMapper(EconomyTaskBillingMapper.class),ledger,posting,new ObjectMapper(),null);
        usage=usageOn("2026-12-27");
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
        var next=quote(A,List.of(COPY,ALT),NEW);
        withdraw(ALT,1);
        publish(ALT,2,59);
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.reassign(A,"payer",1,held.allocationDigest(),next.quoteId(),NEW)));
        assertEquals(1,number("SELECT COUNT(*) FROM economy_team_allocation"));
        withdraw(STORY,1);
        assertEquals(State.RELEASED,locked(A,()->funds.release(A)).state());
        assertEquals(1000,balance("wallet"));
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
        assertEquals(4,number("SELECT COUNT(*) FROM economy_transaction"));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_transaction WHERE business_type='CAPTURE_TASK'"));
        assertEquals(0,number("SELECT SUM(signed_amount_wen) FROM economy_entry"));
    }

    @Test void trioAndSamePriceReplacementNeverReholdOrPayOldTarget() {
        var q=quote(A,List.of(COPY,STORY,FAQ),PLAN);
        assertEquals(200,q.totalWen());
        assertEquals(9,q.totalFeeWen());
        var held=hold(A,q);
        var next=quote(A,List.of(COPY,ALT,FAQ),NEW);
        offer(ALT,2,58);
        var changed=quote(A,List.of(COPY,ALT,FAQ),NEW);
        assertThrows(TaskBillingException.class,()->locked(A,()->funds.reassign(A,"payer",1,held.allocationDigest(),changed.quoteId(),NEW)));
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
        funds=billing(posting);
        assertEquals(State.CAPTURED,capture(held).state());
    }

    @Test void controlsAndFrozenIdentityFailClosedButDoNotStrandRefunds() {
        db.update("UPDATE economy_team_control SET signing=0");
        assertThrows(TaskBillingException.class,()->quote(A,PAIR,PLAN));
        db.update("UPDATE economy_team_control SET signing=1");
        var q=quote(A,PAIR,PLAN);
        db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE owner_type='USER'");
        assertThrows(TaskBillingException.class,()->hold(A,q));
        assertEquals(0,number("SELECT COUNT(*) FROM economy_task_charge"));
        db.update("UPDATE economy_team_eligibility SET funds_class='SYNTHETIC_UNRESTRICTED' WHERE owner_type='USER'");
        var held=hold(A,q);
        db.update("UPDATE economy_team_eligibility SET binding_id=99 WHERE account_id='earn2'");
        assertThrows(TaskBillingException.class,()->capture(held));
        db.update("UPDATE economy_team_eligibility SET binding_id=2 WHERE account_id='earn2'");
        db.update("UPDATE economy_account SET account_id='new' WHERE account_id='earn2'");
        assertThrows(TaskBillingException.class,()->capture(held));
        db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' WHERE owner_type='USER'");
        assertThrows(TaskBillingException.class,()->capture(held));
        var result=locked(A,()->funds.release(A));
        assertEquals(State.RELEASED,result.state());
        assertEquals(result,locked(A,()->funds.release(A)));
        assertEquals(1000,balance("wallet"));
        assertThrows(TaskBillingException.class,()->capture(held));
        assertEquals(2,number("SELECT COUNT(*) FROM economy_transaction"));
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

    @Test void inFlightSurvivesUtcMidnightAndCancellationLateOverrunTripsScopeOnce() {
        start(A);
        start(B);
        mutate(A,()->usage.reserve(A,"working",false,6));
        assertTrue(locked(A,()->usage.consume(A,"working")));
        usage=usageOn("2026-12-28");
        assertFalse(locked(A,()->usage.available(A,false,1)));
        assertTrue(locked(B,()->usage.available(B,false,6)));
        locked(A,()->funds.release(A));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        mutate(B,()->usage.reserve(B,"tomorrow",false,6));
        for (int i=0;i<2;i++) mutate(A,()->usage.reconcile(A,"working",14,false));
        assertThrows(TaskBillingException.class,()->mutate(A,()->usage.reconcile(A,"working",7,false)));
        assertEquals(14,number("SELECT spent_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(0,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-27'"));
        assertEquals(6,number("SELECT pending_micros FROM economy_team_day WHERE utc_day='2026-12-28'"));
        assertFalse(locked(B,()->usage.consume(B,"tomorrow")));
        assertFalse(locked(B,()->usage.available(B,true,4)));
        assertThrows(TaskBillingException.class,()->mutate(B,()->usage.reserve(B,"new",true,4)));
        assertEquals(840,balance("wallet"));
    }
}
