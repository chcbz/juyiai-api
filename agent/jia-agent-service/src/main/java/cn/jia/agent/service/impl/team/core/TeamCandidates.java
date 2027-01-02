package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentWorkAdmission;
import cn.jia.agent.service.*;
import cn.jia.agent.service.impl.AgentServiceImpl.AgentBizException;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

/** Uses the same picker and exact quote authority as single orders. No provider-owner deduplication. */
@Service
public class TeamCandidates {
    public interface Route {
        boolean available(TeamScope scope,String template,TeamState.Target target);
        default boolean ready(TeamScope s,String template,Target target,TaskDeliberationRuntimeLookup runtime) {
            return observe(s,template,target,runtime).getAsBoolean();
        }
        /** Validate persistent evidence now. Only the live signal may be read again after a hold. */
        default BooleanSupplier observe(TeamScope s,String template,Target target,TaskDeliberationRuntimeLookup runtime) {
            return ()->runtime.ready(scope(target.executor())) && available(s,template,target);
        }
        /** Match each slot, then recheck the live executor once after the pricing read. */
        record PreviewRoute(Predicate<Target> matches,BooleanSupplier current) {}
        default Map<Executor,PreviewRoute> discover(TeamScope s,String template,Map<String,Executor> executors,
                                                       TaskDeliberationRuntimeLookup runtime) {
            var scopes=new HashSet<TaskDeliberationRuntimeLookup.Scope>();
            executors.values().forEach(e->scopes.add(scope(e)));
            var ready=runtime.readyScopes(scopes);
            var result=new LinkedHashMap<Executor,PreviewRoute>();
            for (var e:executors.values()) if (ready.contains(scope(e)))
                result.put(e,new PreviewRoute(t->available(s,template,t),()->runtime.ready(scope(e))));
            return result;
        }
    }
    private final AgentExternalServicePolicyService policy;
    private final TaskAssigneeAuthorityService authority;
    private final AgentIdentityService identities;
    private final HostingRentWorkAdmission hosting;
    private final TaskDeliberationRuntimeLookup runtime;
    private final AgentRuntimeDao agents;
    private final TeamStore store;
    private final TeamPolicy teamPolicy;
    public TeamCandidates(AgentExternalServicePolicyService policy,TaskAssigneeAuthorityService authority,
            AgentIdentityService identities,HostingRentWorkAdmission hosting,TaskDeliberationRuntimeLookup runtime,
            AgentRuntimeDao agents,TeamStore store,TeamPolicy teamPolicy) {
        this.policy=policy; this.authority=authority; this.identities=identities; this.hosting=hosting;
        this.runtime=runtime; this.agents=agents; this.store=store; this.teamPolicy=teamPolicy;
    }
    public record Pick(String slot,String agentId) implements Comparable<Pick> {
        @Override public int compareTo(Pick other) {
            int bySlot=slot.compareTo(other.slot);
            return bySlot!=0?bySlot:TeamJson.UTF8.compare(agentId,other.agentId);
        }
    }
    public record Ranked(Target target,int quality,int queue) {}
    private static final int RECOMMENDED_PER_SLOT=8;
    private static final Comparator<Ranked> RANK=Comparator.comparingInt(Ranked::quality).reversed()
            .thenComparingInt(Ranked::queue).thenComparing(r->r.target().executor().agentId(),TeamJson.UTF8);
    public record Pool(Map<Pick,Ranked> rows,boolean truncated) {
        /** Shortlist after eligibility and pricing, never before. Explicit alternates stay in the read guard. */
        public Pool recommended(List<String> slots,List<Pick> preferences,List<Pick> alternates) {
            var selected=new TreeMap<Pick,Ranked>();
            var reservedBindings=new HashSet<Long>();
            var reservedIds=new HashSet<String>();
            for (var group:List.of(preferences,alternates)) for (var pick:group) {
                var row=rows.get(pick);
                if (row==null) throw new TeamFailure("NOT_ELIGIBLE");
                selected.put(pick,row);
                reservedBindings.add(row.target().executor().bindingId());
                reservedIds.add(pick.agentId());
            }
            boolean limited=truncated;
            for (String slot:slots) {
                if (preferences.stream().anyMatch(p->p.slot().equals(slot))) continue;
                var choices=rows.entrySet().stream().filter(e->e.getKey().slot().equals(slot)
                        && !reservedIds.contains(e.getKey().agentId())
                        && !reservedBindings.contains(e.getValue().target().executor().bindingId()))
                        .sorted(Map.Entry.comparingByValue(RANK)).limit(RECOMMENDED_PER_SLOT+1).toList();
                limited|=choices.size()>RECOMMENDED_PER_SLOT;
                choices.stream().limit(RECOMMENDED_PER_SLOT).forEach(e->selected.put(e.getKey(),e.getValue()));
            }
            return new Pool(selected,limited);
        }
        public List<Target> targets(Collection<Pick> picks) {
            return picks.stream().sorted().map(p->{
                var entry=rows.get(p);
                if (entry==null) throw new TeamFailure("NOT_ELIGIBLE");
                return entry.target();
            }).toList();
        }
        public List<Map<String,Object>> candidates(TeamScope s) {
            var ids=new TreeMap<String,Target>(TeamJson.UTF8);
            rows.values().forEach(r->ids.put(r.target().executor().agentId(),r.target()));
            return ids.values().stream().map(t->Map.<String,Object>of("agentId",t.executor().agentId(),"name",t.name(),
                    "ownedByMe",s.ownerJiacn().equals(t.executor().ownerJiacn()),"available",true,"reasonCodes",List.of(),
                    "slots",rows.keySet().stream().filter(k->k.agentId().equals(t.executor().agentId())).map(Pick::slot).sorted().toList())).toList();
        }
    }
    public static List<Pick> picks(Map<String,Object> request,String key) {
        return items(request,key).stream().map(r->new Pick(text(r,"slot"),text(r,"agentId"))).sorted().toList();
    }
    public static List<Pick> picks(List<Target> targets) {
        return targets.stream().map(t->new Pick(t.slot(),t.executor().agentId())).sorted().toList();
    }
    public Pool pool(TeamScope s,TeamTemplates.Template template,Collection<Pick> required,int discover,boolean lock) {
        return pool(s,template,required,discover,lock?Check.LOCK:Check.DISCOVER);
    }
    private enum Check { DISCOVER, LOCK, BINDINGS }
    // Not admission: signing and mandate consumption check the durable scope before live registration.
    Pool lockBindings(TeamScope s,TeamTemplates.Template template,Collection<Pick> required) {
        return pool(s,template,required,0,Check.BINDINGS);
    }
    private static TaskDeliberationRuntimeLookup.Scope scope(Executor e) {
        return new TaskDeliberationRuntimeLookup.Scope(e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId());
    }
    /** Return a transaction-local recheck of the same registrations, not a fresh choice of executors. */
    Runnable requireRuntime(TeamScope s,String template,List<Target> targets,List<Target> alternates) {
        var route=teamPolicy.provider(Route.class);
        var checks=new ArrayList<BooleanSupplier>();
        try {
            for (var group:List.of(targets,alternates)) for (var target:group)
                checks.add(route.observe(s,template,target,runtime));
            Runnable recheck=()->{
                for (var check:checks) if (!check.getAsBoolean()) throw TeamReadinessPending.runtime();
            };
            recheck.run();
            return recheck;
        } catch (AgentTaskExecutionGrantException | AgentBizException | HostingRentApplicationException rejected) {
            throw stale();
        }
    }
    private String displayName(Executor e) {
        var profile=agents.findBoundDisplay(e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId());
        return profile==null?null:profile.name();
    }
    private Pool pool(TeamScope s,TeamTemplates.Template template,Collection<Pick> required,int discover,Check check) {
        boolean lock=check!=Check.DISCOVER;
        var ids=new TreeSet<String>(TeamJson.UTF8);
        required.forEach(p->{require(template.slots().contains(p.slot())); ids.add(p.agentId());});
        boolean truncated=false;
        if (discover>0) {
            String after=null;
            int remaining=discover;
            do {
                var page=policy.candidateIds(s.owner(),s.taskId(),after,Math.min(50,remaining));
                ids.addAll(page.items());
                remaining-=page.items().size();
                String next=page.nextAfterAgentId();
                if (next!=null && (page.items().isEmpty() || next.equals(after))) throw unavailable();
                after=next;
            } while (after!=null && remaining>0);
            truncated=after!=null;
        }
        if (ids.isEmpty()) return new Pool(Map.of(),truncated);
        boolean checkRuntime=check!=Check.BINDINGS;
        var route=checkRuntime?teamPolicy.provider(Route.class):null;
        try {
            var locked=new HashMap<String,TaskAssigneeAuthorityService.Target>();
            if (lock) for (String id:ids) locked.put(id,authority.lockForAssignment(s.tenantId(),s.clientId(),s.ownerJiacn(),id));
            var exact=policy.quoteTargets(s.owner(),s.taskId(),List.copyOf(ids),lock);
            var executors=new LinkedHashMap<String,Executor>();
            for (var q:exact) {
                if (!ids.contains(q.agent()) || executors.containsKey(q.agent()) || !TeamPlan.id(q.provider()) || q.binding()<=0
                        || (s.ownerJiacn().equals(q.provider()) ? q.externalPolicyRevision()!=0 : q.externalPolicyRevision()<=0)) throw stale();
                var e=new Executor(s.tenantId(),s.clientId(),q.provider(),q.agent(),q.binding());
                executors.put(q.agent(),e);
            }
            var slots=template.slots();
            boolean batch=discover>0 && !lock;
            var routes=lock?Map.<Executor,Route.PreviewRoute>of():route.discover(s,template.id(),executors,runtime);
            var capabilities=batch?store.discoverCapabilities(List.copyOf(routes.keySet()),template.id(),slots,System.currentTimeMillis())
                    :Map.<Executor,Map<String,TeamStore.Discovered>>of();
            var result=new TreeMap<Pick,Ranked>();
            for (var q:exact) {
                var e=executors.get(q.agent());
                if (lock) {
                    var target=locked.get(q.agent());
                    Long revision=target.externalPolicyRevision();
                    if (!e.equals(new Executor(target.tenantId(),target.clientId(),target.ownerJiacn(),target.agentId(),target.bindingId()))
                            || (revision==null ? 0L : revision)!=q.externalPolicyRevision()) throw stale();
                }
                var observedRoute=routes.get(e);
                if (!lock && observedRoute==null) continue;
                var offered=capabilities.get(e);
                if (batch && offered==null) continue;
                String profile=batch?null:displayName(e);
                for (String slot:slots) {
                    var observed=batch?offered.get(slot):null;
                    if (batch && (observed==null || observed.expiresAt()<=System.currentTimeMillis())) continue;
                    var cap=batch?observed.capability():store.capability(e,template.id(),slot,System.currentTimeMillis(),lock);
                    if (cap==null || !TeamPlan.id(cap.revision()) || !cap.routeDigest().matches("[0-9a-f]{64}")
                            || cap.quality()<0 || cap.queue()<0) continue;
                    String name=batch?observed.name():profile;
                    var target=new Target(slot,e,q.externalPolicyRevision(),cap.revision(),cap.routeDigest(),
                            TeamPlan.id(name)?name:e.agentId(),cap.recruiter());
                    if (checkRuntime && !(lock?route.ready(s,template.id(),target,runtime):observedRoute.matches().test(target))) continue;
                    result.put(new Pick(slot,e.agentId()),new Ranked(target,cap.quality(),cap.queue()));
                }
            }
            // A provider can expire after accepting an offer. Check only the viable executors,
            // once per agent rather than once per slot, before shortlisting or publishing a price.
            if (!lock && !result.isEmpty()) {
                var viable=result.keySet().stream().map(Pick::agentId).distinct().toList();
                var denied=hosting.unavailableForNewWork(s.tenantId(),s.clientId(),viable);
                result.keySet().removeIf(pick->denied.contains(pick.agentId()));
            }
            // Discovery uses the latest offer for this exact slot and executor. T1 instead
            // verifies the previously frozen offer in hold; do not reselect or reprice it.
            if (!lock && !result.isEmpty()) {
                var members=result.values().stream().map(r->r.target().member()).toList();
                var available=teamPolicy.billing().availableOffers(s.billing(),template.id(),members);
                if (available==null) throw unavailable();
                // No SQL per slot: a provider may have withdrawn while we read capabilities, rent or offers.
                var current=new HashMap<Executor,Boolean>();
                result.values().removeIf(r->!available.contains(r.target().member())
                        || !current.computeIfAbsent(r.target().executor(),e->routes.get(e).current().getAsBoolean()));
            }
            if (!result.keySet().containsAll(required)) throw new TeamFailure(lock?"PLAN_STALE":"NOT_ELIGIBLE");
            if (lock) for (String id:ids) hosting.requireNewWork(s.tenantId(),s.clientId(),id);
            return new Pool(result,truncated);
        } catch (AgentTaskExecutionGrantException | AgentBizException | HostingRentApplicationException rejected) {
            throw new TeamFailure(lock?"PLAN_STALE":"NOT_ELIGIBLE");
        }
    }
    /** The latest offer can exist again even though a withdrawal fenced the original quote. */
    boolean previewAvailable(TeamScope s,String payer,String quoteId,String planDigest) {
        return teamPolicy.billing().previewAvailable(s.billing(),payer,quoteId,planDigest);
    }
    /** Binding ownership is needed for both execution and payout; route liveness is not. */
    void lockBinding(TeamScope s,Executor e) {
        if (!e.tenantId().equals(s.tenantId()) || !e.clientId().equals(s.clientId())) throw stale();
        try {
            if (!List.of(e.agentId()).equals(identities.lockActiveCanonicalAgentIdsInScope(e.tenantId(),e.clientId(),e.ownerJiacn(),List.of(e.agentId())))) throw stale();
            var active=identities.requireActiveIdentityForBinding(e.tenantId(),e.clientId(),e.ownerJiacn(),e.bindingId(),e.agentId());
            if (active==null || !Objects.equals(active.getBindingId(),e.bindingId()) || !e.agentId().equals(active.getCanonicalAgentId())
                    || !e.ownerJiacn().equals(active.getOwnerJiacn()) || !e.tenantId().equals(active.getTenantId()) || !e.clientId().equals(active.getClientId())) throw stale();
        } catch (AgentBizException lost) { throw stale(); }
    }
    /** Closing new business is not revocation. Revalidate E and route, never the new-order policy. */
    public void inFlight(TeamScope s,String template,Target target) {
        var e=target.executor();
        lockBinding(s,e);
        var cap=store.capability(e,template,target.slot(),System.currentTimeMillis(),true);
        if (cap==null || !target.capabilityRevision().equals(cap.revision()) || !target.routeDigest().equals(cap.routeDigest())) throw stale();
    }
    public static void distinct(List<Target> targets) {
        if (targets.stream().map(t->t.executor().agentId()).distinct().count()!=targets.size()
                || targets.stream().map(t->t.executor().bindingId()).distinct().count()!=targets.size()
                || targets.stream().map(Target::slot).distinct().count()!=targets.size()) throw new TeamFailure("NOT_ELIGIBLE");
    }
    public record Match(List<Target> targets,long quality,long queue) {}
    /** Pinned slots never fall back. Budget counts visited edges, not only successful complete matches. */
    public static List<Match> search(Pool pool,List<String> slots,Collection<Pick> allowed,int budget) {
        return search(pool,slots,allowed,List.of(),budget);
    }
    public static List<Match> search(Pool pool,List<String> slots,Collection<Pick> allowed,List<Pick> alternates,int budget) {
        return search(pool,slots,allowed,alternates,budget,false);
    }
    /** Direct previews have no price ceiling. Keep the entire best quality band for pricing.
     * Mandates and replacements need lower bands too, so use the exhaustive search above. */
    public static List<Match> bestRecommendations(Pool shortlist,List<String> slots,List<Pick> preferences,List<Pick> alternates,int budget) {
        return search(shortlist,slots,preferences,alternates,budget,true);
    }
    private static List<Match> search(Pool pool,List<String> slots,Collection<Pick> allowed,List<Pick> alternates,int budget,boolean bestOnly) {
        var choices=new ArrayList<List<Ranked>>();
        for (String slot:slots) {
            var pin=allowed.stream().filter(p->p.slot().equals(slot)).toList();
            choices.add(pool.rows().entrySet().stream().filter(e->slot.equals(e.getKey().slot())
                    && (pin.isEmpty() || pin.contains(e.getKey())) && !alternates.contains(e.getKey()))
                    .map(Map.Entry::getValue).sorted(RANK).toList());
        }
        // Ignoring binding collisions can only overestimate the remaining attainable quality.
        long[] upper=bestOnly?new long[slots.size()+1]:null;
        if (bestOnly) for (int i=choices.size()-1;i>=0;i--) {
            var rows=choices.get(i);
            upper[i]=upper[i+1]+(rows.isEmpty()?0:rows.getFirst().quality());
        }
        var matches=new ArrayList<Match>();
        explore(choices,new ArrayList<>(),new int[]{budget},matches,0,upper);
        if (matches.isEmpty() && pool.truncated()) throw new TeamFailure("TEAM_LIMIT");
        return matches.stream().sorted(Comparator.comparingLong(Match::quality).reversed().thenComparingLong(Match::queue)).toList();
    }
    private static void explore(List<List<Ranked>> choices,List<Ranked> path,int[] budget,List<Match> result,long quality,long[] upper) {
        int depth=path.size();
        if (depth==choices.size()) {
            if (upper!=null && !result.isEmpty() && quality>result.getFirst().quality()) result.clear();
            result.add(new Match(path.stream().map(Ranked::target).toList(),quality,path.stream().mapToLong(Ranked::queue).sum()));
            return;
        }
        for (var r:choices.get(depth)) {
            if (--budget[0]<0) throw new TeamFailure("TEAM_LIMIT");
            long next=quality+r.quality();
            // RANK is quality-descending. A tie may still win on price, so never prune equality.
            if (upper!=null && !result.isEmpty() && next+upper[depth+1]<result.getFirst().quality()) break;
            var e=r.target().executor();
            if (path.stream().anyMatch(p->p.target().executor().agentId().equals(e.agentId()) || p.target().executor().bindingId()==e.bindingId())) continue;
            path.add(r); explore(choices,path,budget,result,next,upper); path.removeLast();
        }
    }
}
