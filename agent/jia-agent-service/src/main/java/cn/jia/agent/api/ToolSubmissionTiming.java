package cn.jia.agent.api;

import java.util.EnumMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One synchronous HTTP attempt. No order identifiers, input, or exception text. */
final class ToolSubmissionTiming implements TransactionSynchronization {
    enum Phase { WINDOW, REPLAY_LOOKUP, BEGIN, IDEMPOTENCY, TERMS, CAPACITY, CREATE, ASSIGN, RECEIPT, FINISH, COMMIT, AFTER_COMMIT, ROLLBACK, RELEASE }
    private final LongSupplier clock;
    private final EnumMap<Phase,Long> micros=new EnumMap<>(Phase.class);
    private final long start;
    private long since;
    private Phase phase=Phase.WINDOW;
    private boolean replay;
    private Phase failure;
    private int completion=-1;

    ToolSubmissionTiming(){this(System::nanoTime);}
    ToolSubmissionTiming(LongSupplier clock){this.clock=clock;start=since=clock.getAsLong();}
    void next(Phase next){
        long now=clock.getAsLong();
        micros.merge(phase,TimeUnit.NANOSECONDS.toMicros(now-since),Long::sum);
        phase=next;since=now;
    }
    void transaction(){
        next(Phase.IDEMPOTENCY);
        if(TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.registerSynchronization(this);
    }
    void failed(){failure=phase;}
    void replay(){replay=true;}
    // Bracket Spring's commit path, not just the JDBC driver's commit call.
    @Override public void beforeCompletion(){next(Phase.COMMIT);}
    @Override public void afterCommit(){next(Phase.AFTER_COMMIT);}
    @Override public void afterCompletion(int status){completion=status;next(Phase.RELEASE);}
    String summary(String outcome){
        var stopped=failure==null?phase:failure;
        next(Phase.RELEASE);
        if(completion==STATUS_ROLLED_BACK && micros.containsKey(Phase.COMMIT))micros.put(Phase.ROLLBACK,micros.remove(Phase.COMMIT));
        return "tool_submission outcome="+outcome+" replay="+replay+" last="+stopped+
                " total_us="+TimeUnit.NANOSECONDS.toMicros(since-start)+" phases_us="+micros;
    }
    void log(String outcome){LoggerFactory.getLogger(PublishedToolOrdersController.class).info(summary(outcome));}
}
