package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.position.PositionSkillException;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** HTTP bursts only. Never hold a JDBC transaction while waiting for the next wave. */
final class ToolSubmissionWindow {
    private record Owner(String tenant,String client,String user) {}
    private final Map<String,Owner> running=new HashMap<>();
    private final Map<String,Owner> waiting=new LinkedHashMap<>();
    private final int slots,perOwner,maxWaiting;
    private final long budget;

    ToolSubmissionWindow(int slots,int maxWaiting,long millis){
        this.maxWaiting=maxWaiting;
        this.slots=slots;perOwner=Math.max(1,slots/2);budget=TimeUnit.MILLISECONDS.toNanos(millis);
    }
    <T> T submit(Actor actor,String operation,Supplier<T> place,Supplier<T> replayOnly){
        var owner=new Owner(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        if(!enter(owner,operation))return replayOnly.get();
        try{return place.get();}
        finally{ synchronized(this){running.remove(operation);notifyAll();} }
    }
    private boolean eligible(Owner owner){
        return running.size()<slots && java.util.Collections.frequency(running.values(),owner)<perOwner;
    }
    private synchronized boolean enter(Owner owner,String operation){
        // A duplicate must not be reported as NOT_CREATED while the first request can still commit.
        if(running.containsKey(operation)||waiting.containsKey(operation))
            throw new PositionSkillException(409,"TOOL_SUBMISSION_PENDING");
        if(waiting.isEmpty() && eligible(owner)){running.put(operation,owner);return true;}
        if(waiting.size()>=maxWaiting || waiting.containsValue(owner) || TransactionSynchronizationManager.isActualTransactionActive())return false;
        long deadline=System.nanoTime()+budget;
        waiting.put(operation,owner);
        try{
            for(;;){
                long left=deadline-System.nanoTime();
                if(left<=0)return false;
                // Skip a capped owner without blocking the first eligible waiter behind it.
                if(eligible(owner) && owner.equals(waiting.values().stream().filter(this::eligible).findFirst().orElse(null))){
                    running.put(operation,owner);return true;
                }
                TimeUnit.NANOSECONDS.timedWait(this,left);
            }
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();throw new PositionSkillException(503,"TOOL_SUBMISSION_INTERRUPTED");
        }finally{waiting.remove(operation);notifyAll();}
    }
}
