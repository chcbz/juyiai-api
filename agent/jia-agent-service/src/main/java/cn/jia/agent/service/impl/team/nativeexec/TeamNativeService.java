package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Claim;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Eligibility;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.concurrent.TimeUnit;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.id;
import static cn.jia.agent.service.impl.team.nativeexec.NativeAttempts.*;
import static cn.jia.agent.service.impl.team.nativeexec.NativeWire.*;

/** Isolated synthetic lane only. No ordinary conversation, skill, model or billing fallback. */
@Service
@Profile("!prod & !production")
@ConditionalOnProperty(name="cyf.team.native-isolated-enabled",havingValue="true")
public class TeamNativeService implements DispatchPorts.Native, TeamExchange.Gateway, TeamCandidates.Route, TeamSupplyService.Evidence {
    // Local discovery hints only. Never retain a Proof or its token verifier.
    private record Session(AgentRuntimeAuthentication.Scope subject,String boot,Object channel) {}
    private record Declaration(Set<String> templates,long observedNanos) {}
    private static final int MAX_DECLARATIONS=4096;
    private static final long DECLARATION_TTL=TimeUnit.MINUTES.toNanos(5);
    private final LinkedHashMap<Session,Declaration> declarations=new LinkedHashMap<>();
    private final NativeAttempts rows;
    private final TeamAuthority authority;
    private final TeamStore teams;
    private final AgentTaskWorkItemDao work;
    private final AgentTaskMemberDao members;
    private final AgentTaskMetaDao roots;
    private final AgentRuntimeDao runtimes;
    private final AgentRuntimeAuthenticationService auth;
    private final PersonalWorkspaceDao workspace;
    private final PersonalWorkspaceStorage storage;
    private final PersonalWorkspaceExecutionDao executions;
    private final ObjectProvider<TeamBilling.Usage> usage;
    private final ObjectProvider<TeamExchange.Projection> projection;
    private final ObjectProvider<NativeConversationWorkDiscovery> discovery;
    private final Environment env;
    public TeamNativeService(JdbcTemplate db,TeamAuthority authority,TeamStore teams,AgentTaskWorkItemDao work,
            AgentTaskMemberDao members,AgentTaskMetaDao roots,AgentRuntimeDao runtimes,AgentRuntimeAuthenticationService auth,
            PersonalWorkspaceDao workspace,PersonalWorkspaceStorage storage,PersonalWorkspaceExecutionDao executions,
            ObjectProvider<TeamBilling.Usage> usage,ObjectProvider<TeamExchange.Projection> projection,
            ObjectProvider<NativeConversationWorkDiscovery> discovery,Environment env) {
        rows=new NativeAttempts(db); this.authority=authority; this.teams=teams; this.work=work; this.members=members;
        this.roots=roots; this.runtimes=runtimes; this.auth=auth; this.workspace=workspace; this.storage=storage;
        this.executions=executions; this.usage=usage; this.projection=projection; this.discovery=discovery; this.env=env;
    }
    private static long now() { return System.currentTimeMillis(); }
    private boolean enabled(String key) { return "true".equals(env.getProperty("cyf.team."+key)); }
    private long reserve() { return env.getProperty("cyf.team.native-max-cost-micros",Long.class,0L); }
    @Override public boolean ready(TeamScope s) {
        return enabled("native-isolated-enabled") && TeamPolicy.isolatedScope(env,s) && reserve()>0
                && usage.getIfUnique()!=null && projection.getIfUnique()!=null;
    }
    public static String routeDigest(String installationId,String hostId) {
        return digest(List.of(PROTOCOL,"synthetic",installationId,hostId));
    }
    private static String boot(Proof p) {
        return digest(List.of(p.installationId(),p.hostId(),p.scope().runtimeInstanceId(),p.sessionGeneration(),p.userId(),p.authEpoch()));
    }
    private static Target target(Current c,String node) { return c.frozen().target(c.frozen().plan().node(node).slot()); }
    private static boolean last(Current c,String node) { return "FINAL".equals(c.frozen().plan().node(node).kind()); }
    private Session session(Proof proof) {
        var channel=auth.currentChannelIdentity(proof);
        return channel==null?null:new Session(proof.scope(),boot(proof),channel);
    }
    private Set<String> declare(Session session,String header) {
        Set<String> templates=switch (header) {
            case "notice:1" -> Set.of("notice:1");
            case "notice:1 campaign:1 campaign-trio:1" -> Set.of("notice:1","campaign:1","campaign-trio:1");
            case null, default -> Set.of();
        };
        synchronized (declarations) {
            if (templates.isEmpty()) declarations.remove(session);
            else {
                declarations.putLast(session,new Declaration(templates,System.nanoTime()));
                if (declarations.size()>MAX_DECLARATIONS) declarations.pollFirstEntry();
            }
        }
        return templates;
    }
    private boolean declared(Proof proof,String template) {
        return declared(session(proof),template);
    }
    private boolean declared(Session session,String template) {
        if (session==null) return false;
        synchronized (declarations) {
            var d=declarations.get(session);
            return d!=null && System.nanoTime()-d.observedNanos()<DECLARATION_TTL && d.templates().contains(template);
        }
    }
    // New business only. Existing nodes use accepting() and their signed grant.
    private Predicate<TeamState.Executor> newWorkPolicy(TeamScope scope) {
        if (!env.matchesProfiles("grey")) return e->true;
        if (!enabled("supply.enabled")) return e->false;
        var allowed=new HashSet<>(Arrays.asList(env.getProperty("cyf.team.grey-policy-agent-ids", "").split(",",-1)));
        return e->scope.ownerJiacn().equals(e.ownerJiacn()) || allowed.contains(e.agentId());
    }
    @Override public boolean available(TeamScope scope,String template,Target target) {
        return newWorkPolicy(scope).test(target.executor()) && accepting(scope,template,target);
    }
    @Override public BooleanSupplier observe(TeamScope scope,String template,Target target,TaskDeliberationRuntimeLookup runtime) {
        if (!newWorkPolicy(scope).test(target.executor())) return ()->false;
        var proof=online(scope,template,target);
        return current(proof==null?null:session(proof),template,runtime);
    }
    private BooleanSupplier current(Session observed,String template,TaskDeliberationRuntimeLookup runtime) {
        return ()->observed!=null && auth.matchesObservedChannel(observed.subject(),observed.channel(),
                channel->readyOnChannel(observed,channel,template,runtime));
    }
    private boolean readyOnChannel(Session session,AgentRuntimeAuthenticationService.RecommendationChannel channel,
                                   String template,TaskDeliberationRuntimeLookup runtime) {
        if (session==null) return false;
        var p=session.subject();
        var subject=new TaskDeliberationRuntimeLookup.Scope(p.tenantId(),p.clientId(),p.ownerJiacn(),p.agentId());
        // Check the declaration first: the discussion receipt must still match this exact channel afterwards.
        return declared(session,template) && runtime.readyForRecommendation(subject,channel.sessionId(),channel);
    }
    private boolean supports(TeamScope scope,String template) {
        return ready(scope) && (template.equals("notice:1")
                || enabled("native-promotion") && Set.of("campaign:1","campaign-trio:1").contains(template));
    }
    private static boolean inScope(TeamScope scope,TeamState.Executor e) {
        return scope.tenantId().equals(e.tenantId()) && scope.clientId().equals(e.clientId()) && safe(e.agentId());
    }
    /** Request-local route digest and opaque session identity. Never retain the proof or callback channel. */
    @Override public Map<TeamState.Executor,PreviewRoute> discover(TeamScope scope,String template,
            Map<String,TeamState.Executor> executors,TaskDeliberationRuntimeLookup runtime) {
        if (!supports(scope,template)) return Map.of();
        var bindings=new HashMap<String,Long>();
        var accepts=newWorkPolicy(scope);
        for (var e:executors.values()) if (inScope(scope,e) && accepts.test(e)) bindings.put(e.agentId(),e.bindingId());
        if (bindings.isEmpty()) return Map.of();
        var result=new LinkedHashMap<TeamState.Executor,PreviewRoute>();
        auth.observeBoundChannels(scope.tenantId(),scope.clientId(),bindings,(proof,channel)->{
            var e=executors.get(proof.scope().agentId());
            var observed=session(proof);
            if (!matches(e,proof) || !readyOnChannel(observed,channel,template,runtime)) return;
            String digest=routeDigest(proof.installationId(),proof.hostId());
            result.put(e,new PreviewRoute(t->PROTOCOL.equals(t.capabilityRevision()) && digest.equals(t.routeDigest()),
                    current(observed,template,runtime)));
        });
        return result;
    }
    private boolean accepting(TeamScope scope,String template,Target target) {
        var proof=online(scope,template,target);
        return proof!=null && declared(proof,template);
    }
    private Proof online(Current c,Target t) {
        return online(c.scope(),c.frozen().plan().template(),t);
    }
    private Proof online(TeamScope scope,String template,Target t) {
        var e=t.executor();
        if (!inScope(scope,e) || !supports(scope,template) || !PROTOCOL.equals(t.capabilityRevision())) return null;
        var cap=teams.capability(e,template,t.slot(),now(),false);
        if (cap==null || !PROTOCOL.equals(cap.revision()) || !t.routeDigest().equals(cap.routeDigest())) return null;
        var proof=registered(e);
        return proof!=null && t.routeDigest().equals(routeDigest(proof.installationId(),proof.hostId())) ? proof : null;
    }
    // Initial publication cannot depend on a capability row that has not been written yet.
    @Override public String verifiedRoute(TeamState.Executor e,String template) {
        if (!enabled("native-isolated-enabled") || !safe(e.agentId())
                || !("notice:1".equals(template) || enabled("native-promotion") && Set.of("campaign:1","campaign-trio:1").contains(template))) return null;
        var proof=registered(e);
        return proof!=null && declared(proof,template) ? routeDigest(proof.installationId(),proof.hostId()) : null;
    }
    private static boolean matches(TeamState.Executor e,Proof p) {
        return p!=null && e.ownerJiacn().equals(p.scope().ownerJiacn()) && e.agentId().equals(p.scope().agentId())
                && e.tenantId().equals(p.scope().tenantId()) && e.clientId().equals(p.scope().clientId());
    }
    private Proof registered(TeamState.Executor e) {
        Proof p;
        try { p=auth.currentRegisteredProof(e.tenantId(),e.clientId(),e.agentId()); }
        catch (IllegalArgumentException offline) { return null; }
        var r=runtimes.findInScope(e.tenantId(),e.clientId(),e.agentId());
        if (!matches(e,p) || r==null
                || !e.agentId().equals(r.getAgentId()) || !e.ownerJiacn().equals(r.getOwnerJiacn()) || !Objects.equals(e.bindingId(),r.getBindingId())) return null;
        return p;
    }
    @Override public boolean busy(TeamState.Executor actor) { return rows.busy(actor); }
    @Override public Eligibility eligibility(Current c,String node) {
        if (!accepting(c.scope(),c.frozen().plan().template(),target(c,node))) return Eligibility.NOT_ELIGIBLE;
        return switch (usage.getIfUnique().headroom(c.scope().billing(),last(c,node),reserve())) {
            case AVAILABLE -> Eligibility.READY;
            case UNAVAILABLE -> Eligibility.NOT_ELIGIBLE;
            case EXCEEDED -> Eligibility.BUDGET_EXCEEDED;
        };
    }
    private View view(Current c,String nodeId) {
        var s=c.scope(); var plan=c.frozen().plan(); var node=plan.node(nodeId);
        var raw=new ArrayList<Input>();
        for (var source:plan.sources()) if (node.sources().contains(source.slot())) {
            var file=workspace.findVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),source.fileId(),Integer.parseInt(source.version()));
            check(file!=null && source.sha256().equals(file.getContentHash()) && source.byteLength()==file.getByteLength());
            raw.add(new Input(new Ref(source.slot(),"SOURCE",source.version(),source.sha256(),""+source.byteLength()),
                    file.getContentMimeType(),file.getStorageUri(),null));
        }
        return project(node,raw,projection.getIfUnique().inputs(c,nodeId));
    }
    private AgentTaskWorkItemEntity item(TeamScope s,String workId) {
        return work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),workId);
    }
    @Override public void enqueue(Current c,Claim a) {
        var s=c.scope(); var r=c.run(); var t=target(c,a.nodeId()); var e=t.executor();
        check(t.equals(authority.requireTarget(s,r.planId(),r.generation(),a.nodeId(),a.workItemId(),e,true)) && eligibility(c,a.nodeId())==Eligibility.READY);
        var w=item(s,a.workItemId());
        check("claimed".equals(w.getStatus()) && w.getAttemptCount()==a.attemptNo() && w.getLeaseToken()!=null
                && w.getLeaseUntil()==a.leaseUntil() && now()<a.leaseUntil() && safe(a.executionId()) && safe(a.runId()));
        var b=new Binding(); b.workUntil=a.leaseUntil(); b.workVersion=w.getVersion();
        b.child=new Child(s,r.planId(),r.generation(),r.grantId(),r.grantVersion(),r.assignmentRevision(),t.slot(),e,
                t.policyRevision(),t.capabilityRevision(),t.routeDigest(),a,id("tc_"),id("tm_"),w.getVersion(),digest(w.getLeaseToken()),
                a.attemptNo(),now()+300000,reserve(),view(c,a.nodeId()).commitment(),c.frozen().planDigest(),ACTIONS);
        b.digest=digest(b.child); rows.insert(b);
        var notifier=discovery.getIfUnique();
        if (notifier!=null) notifier.afterCommit(new NativeConversationWorkAvailable(s.tenantId(),s.clientId(),e.agentId()));
    }
    private Target identity(Current c,Row row) {
        var b=row.binding(); var g=b.child; var a=g.claim(); var r=c.run();
        check(row.scope().equals(g.scope()) && row.generation()==g.generation() && row.generation()==r.generation()
                && r.planId().equals(g.plan()) && r.grantId().equals(g.parent()) && r.grantVersion()==g.parentVersion()
                && r.assignmentRevision()==g.assignment() && c.frozen().planDigest().equals(g.planDigest())
                && a.nodeId().equals(row.node()) && a.workItemId().equals(row.work()) && a.attemptNo()==row.number()
                && a.executionId().equals(row.execution()) && a.runId().equals(row.run()) && c.ref(row.node()).workItemId().equals(row.work())
                && ACTIONS.equals(g.actions()) && b.digest.equals(digest(g)));
        var t=target(c,row.node());
        check(t.executor().equals(g.actor()) && t.slot().equals(g.slot()) && t.policyRevision()==g.policyRevision()
                && t.capabilityRevision().equals(g.capability()) && t.routeDigest().equals(g.route()));
        return t;
    }
    private AgentTaskWorkItemEntity verifyWork(Row row) {
        var b=row.binding(); var w=item(row.scope(),row.work());
        check(w!=null && (row.phase().equals("CLAIMED")?"claimed":"running").equals(w.getStatus())
                && Objects.equals(b.workVersion,w.getVersion()) && Objects.equals(b.workUntil,w.getLeaseUntil())
                && w.getAttemptCount()==row.number() && w.getLeaseToken()!=null && b.child.workHash().equals(digest(w.getLeaseToken()))
                && b.child.actor().agentId().equals(w.getAssigneeAgentId()));
        return w;
    }
    private View authorized(Current c,Row row,Target t) {
        var b=row.binding();
        check(row.active() && t.equals(authority.requireTarget(c.scope(),c.run().planId(),row.generation(),row.node(),row.work(),t.executor(),b.started==0)));
        verifyWork(row); var v=view(c,row.node()); check(v.commitment().equals(b.child.inputs())); return v;
    }
    private interface Operation<T> { T apply(AgentTaskMetaEntity root,Current c,Row row,View view); }
    private enum Access { WORK, FAILURE, RECEIPT }
    private <T> T access(Proof proof,Hint h,Access mode,Operation<T> op) {
        return authority.locked(h.scope(),(root,c)->auth.withFence(proof,false,()->{
            var row=rows.lock(c.scope(),h.execution()); var t=identity(c,row);
            if (!h.run().equals(row.run()) || !proof.equals(online(c,t))) throw missing();
            if (mode==Access.RECEIPT) { authority.active(c); return op.apply(root,c,row,null); }
            var b=row.binding();
            check(b.boot.isEmpty()?row.phase().equals("CLAIMED"):b.boot.equals(boot(proof)));
            var v=authorized(c,row,t);
            if (!row.phase().equals("STAGED")) check(now()<(b.boot.isEmpty()?Math.min(b.workUntil,b.child.hardUntil()):b.expiry()));
            // Discovery can withdraw a template while a download is in flight. Recheck here on
            // both sides of storage I/O. A consumed call must still be able to finish once.
            if (mode==Access.WORK && b.started==0) check(declared(proof,c.frozen().plan().template()));
            return op.apply(root,c,row,v);
        }));
    }
    private Hint locate(Proof proof,String execution,String run) {
        var s=proof.scope(); require(safe(execution) && safe(run));
        return rows.locate(s.tenantId(),s.clientId(),s.agentId(),s.ownerJiacn(),execution,run);
    }
    public List<Map<String,String>> commands(Proof proof,String header) {
        var session=session(proof);
        if (session==null) return List.of();
        var templates=declare(session,header);
        if (templates.isEmpty()) return List.of();
        var supported=enabled("native-promotion")?templates:Set.of("notice:1");
        var s=proof.scope(); var out=new ArrayList<Map<String,String>>();
        for (var h:rows.inbox(s.tenantId(),s.clientId(),s.agentId(),s.ownerJiacn(),supported)) {
            try {
                out.add(access(proof,h,Access.WORK,(root,c,row,v)->{
                    var template=c.frozen().plan().template();
                    check(row.phase().equals("CLAIMED") && templates.contains(template));
                    var g=row.binding().child;
                    return Map.of("schema",PROTOCOL,"executionId",row.execution(),"runId",row.run(),"actorAgentId",s.agentId(),
                            "commandId",g.commandId(),"messageId",g.messageId());
                }));
            } catch (TeamFailure lost) { if (lost.status()!=404 && lost.status()!=409) throw lost; }
        }
        return session.channel()==auth.currentChannelIdentity(proof)?List.copyOf(out):List.of();
    }
    private static String fence(Binding b,Map<String,Object> fence) {
        exact(fence,"version","token");
        if (!(fence.get("token") instanceof String token) || !b.tokenHash.equals(digest(token))
                || !Long.toString(b.child.nativeEpoch()).equals(fence.get("version"))) throw expired();
        return token;
    }
    private static void epochs(Binding b,Map<String,Object> m) {
        check(b.digest.equals(m.get("bindingDigest")) && Long.toString(b.child.workEpoch()).equals(m.get("workEpoch"))
                && Long.toString(b.child.nativeEpoch()).equals(m.get("nativeEpoch")));
    }
    private void working(AgentTaskMetaEntity root,Current c,Row row,long at) {
        var s=c.scope(); var r=c.run(); var agent=row.binding().child.actor().agentId();
        var member=members.findByTaskAndAgentForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),agent);
        if ("accepted".equals(member.getMemberStatus())) {
            var change=new AgentTaskMemberDTO(); BeanUtils.copyProperties(member,change);
            change.setMemberStatus("working"); change.setStartedAt(at); change.setLastHeartbeatAt(at);
            check(members.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),agent,member.getVersion(),change)==1);
        } else check("working".equals(member.getMemberStatus()));
        if (!"running".equals(root.getRewardStatus())) check(roots.updateStatusByVersionInOwnerScope(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                root.getTaskVersion(),"running",root.getStartedAt()==null?at:root.getStartedAt(),null,null)==1);
        var next=new Run(r.planId(),r.generation(),r.assignmentRevision(),r.grantId(),r.grantVersion(),r.controlVersion(),
                Math.incrementExact(r.eventVersion()),r.paused(),r.initialized(),r.replacementEnabled(),r.changes(),r.replacementVersion(),
                r.reserveTransactionId(),r.allocationRevision(),r.allocationDigest(),r.holdState(),"",at);
        authority.advance(s,r,next,"STARTED",row.node());
    }
    private Map<String,Object> lease(Proof p,AgentTaskMetaEntity root,Current c,Row row,boolean first,Map<String,Object> m) {
        var b=row.binding(); var s=row.scope(); String token;
        if (first) {
            exact(m,"commandId","messageId");
            check(row.phase().equals("CLAIMED") && b.child.commandId().equals(m.get("commandId")) && b.child.messageId().equals(m.get("messageId")));
            token=UUID.randomUUID().toString(); b.boot=boot(p); b.tokenHash=digest(token);
        } else {
            check(Set.of("LEASED","RESERVED","STARTED").contains(row.phase())); token=fence(b,m);
        }
        var w=verifyWork(row); long at=now();
        var change=new AgentTaskWorkItemDTO(); BeanUtils.copyProperties(w,change); change.setStatus("running");
        change.setLeaseUntil(Math.min(b.child.hardUntil(),Math.max(b.workUntil,at+60000)));
        check((first || at<b.expiry()) && work.updateActiveLeaseByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),row.work(),
                w.getAssigneeAgentId(),w.getLeaseToken(),w.getStatus(),b.workUntil,b.workVersion,at,change)==1);
        b.workUntil=change.getLeaseUntil(); b.workVersion++; b.nativeUntil=Math.min(b.child.hardUntil(),at+45000);
        if (first) working(root,c,row,at);
        check(now()<b.expiry()); rows.save(row,first?"LEASED":row.phase(),true,b.expiry());
        return Map.of("executionId",row.execution(),"version",""+b.child.nativeEpoch(),"token",token,"expiresAt",Math.min(b.workUntil,b.nativeUntil));
    }
    public Object post(Proof proof,String execution,String run,String action,String manifestId,Map<String,Object> data) {
        var h=locate(proof,execution,run);
        if (action.equals("receipt")) {
            exact(data,"bindingDigest","workEpoch","nativeEpoch");
            return access(proof,h,Access.RECEIPT,(root,c,row,v)->{
                epochs(row.binding(),data);
                String phase=switch (row.phase()) {
                    case "STAGED","ADOPTED","SUBMITTED","RESERVED","STARTED","RECONCILING" -> row.phase();
                    case "NOT_STARTED","REJECTED","WITHDRAWN","FAILED" -> "REJECTED";
                    case "LEASED" -> "RECONCILING";
                    default -> "LATE";
                };
                return row.journal().receipt.isEmpty()?Map.of("disposition",phase):Map.of("disposition",phase,"receiptId",row.journal().receipt);
            });
        }
        var mode="failure".equals(action)?Access.FAILURE:Access.WORK;
        return access(proof,h,mode,(root,c,row,v)->{
            var b=row.binding(); var j=row.journal(); var s=row.scope();
            switch (action) {
                case "lease","renew": return lease(proof,root,c,row,action.equals("lease"),data);
                case "context","inputs":
                    fence(b,data); check(row.phase().equals("LEASED"));
                    if (action.equals("context")) return v.context(c.frozen().plan(),b);
                    return Map.of("schemaVersion",6,"executionId",execution,"leaseVersion",""+b.child.nativeEpoch(),
                            "snapshotSha256",v.inputDigest(),"noReferencedMaterials",false,"inputs",v.files().stream().map(Input::wire).toList());
                case "admission":
                    exact(data,"fence","bindingDigest","workEpoch","nativeEpoch","inputDigest","mountedRefs");
                    fence(b,map(data.get("fence"))); epochs(b,data);
                    check(v.inputDigest().equals(data.get("inputDigest")) && canonical(v.refs()).equals(canonical(data.get("mountedRefs")))
                            && List.copyOf(j.delivered).equals(v.refs().stream().map(Ref::refId).toList()));
                    check(Set.of("LEASED","RESERVED").contains(row.phase()) && reserve()==b.child.reserve());
                    if (row.phase().equals("LEASED")) {
                        usage.getIfUnique().reserve(s.billing(),execution,last(c,row.node()),b.child.reserve());
                        b.admission=id("ta_"); check(now()<b.expiry()); rows.save(row,"RESERVED",true,b.expiry());
                    }
                    return Map.of("admissionId",b.admission,"limits",LIMITS,"expiresAtMs",""+b.child.hardUntil());
                case "consume":
                    exact(data,"fence","bindingDigest","workEpoch","nativeEpoch","admissionId");
                    fence(b,map(data.get("fence"))); epochs(b,data);
                    check(row.phase().equals("RESERVED") && !b.admission.isEmpty() && b.admission.equals(data.get("admissionId"))
                            && b.started==0 && reserve()==b.child.reserve() && enabled("dispatch-enabled") && !c.run().paused());
                    check(usage.getIfUnique().consume(s.billing(),execution));
                    executions.appendMember(new PersonalWorkspaceExecutionDao.MemberIdentity(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                            execution,run,b.digest),null);
                    b.started=now(); check(b.started<b.expiry()); rows.save(row,"STARTED",true,b.expiry());
                    // Never replay this response. A lost response permits only a receipt query.
                    return Map.of("admissionId",b.admission,"disposition","STARTED");
                case "commit":
                    fence(b,map(data.get("fence")));
                    check(Set.of("STARTED","STAGED").contains(row.phase()) && b.started>0);
                    validate(row,v,manifestId,data);
                    if (row.phase().equals("STARTED")) {
                        // Sealing is not a bill. The reservation fixes whether an internal receipt is required.
                        usage.getIfUnique().staged(s.billing(),execution);
                        j.receipt=id("ts_"); j.manifest=manifestId; j.sealedAt=now();
                        check(j.sealedAt>=b.started && j.sealedAt<b.expiry()); j.proof=sealProof(row);
                        rows.save(row,"STAGED",true,j.sealedAt);
                    } else check(j.manifest.equals(manifestId) && j.proof.equals(sealProof(row)));
                    return Map.of("receiptId",j.receipt,"disposition","STAGED");
                case "failure":
                    exact(data,"fence","code"); fence(b,map(data.get("fence"))); require("AGENT_DELIVERY_FAILED".equals(data.get("code")));
                    check(Set.of("LEASED","RESERVED","STARTED").contains(row.phase()));
                    if (b.started==0) withdraw(row,false); else unknown(row);
                    return new PersonalWorkspaceExecutionService.RuntimeFailure(execution,run,
                            new SkillExecutionService.ScopeView("TASK",execution,""+row.generation(),s.taskId()),b.child.actor().agentId(),
                            b.started==0?"FAILED":"RECONCILING","AGENT_DELIVERY_FAILED");
                default: throw invalid();
            }
        });
    }
    /** Never hold a task or session lock during storage I/O. Recheck the entire projection before release. */
    public byte[] content(Proof p,String execution,String run,String ref,Map<String,Object> data) {
        var h=locate(p,execution,run); var s=h.scope();
        Input input=access(p,h,Access.WORK,(root,c,row,v)->{
            fence(row.binding(),data); check(row.phase().equals("LEASED")); return v.input(ref);
        });
        var r=input.ref();
        byte[] bytes=input.bytes()!=null?input.bytes():storage.read(new PersonalWorkspaceStorage.Scope(s.tenantId(),s.clientId(),s.ownerJiacn()),
                input.location(),r.sha256(),Long.parseLong(r.byteLength()),input.mime()).content();
        utf8(bytes); check(r.sha256().equals(hash(bytes)) && r.byteLength().equals(""+bytes.length));
        return access(p,h,Access.WORK,(root,c,row,v)->{
            fence(row.binding(),data); check(row.phase().equals("LEASED") && v.input(ref).ref().equals(r));
            if (row.journal().delivered.add(ref)) rows.save(row,row.phase(),true,row.binding().expiry());
            return bytes;
        });
    }
    public Map<String,String> upload(Proof p,String execution,String run,String output,Map<String,Object> data,
                                      String name,String mime,byte[] bytes,String sha) {
        return access(p,locate(p,execution,run),Access.WORK,(root,c,row,v)->{
            var b=row.binding(); fence(b,data); check(row.phase().equals("STARTED") && b.started>0);
            var result=stage(b,row.journal(),v,output,new Upload(name,mime,bytes,sha));
            check(now()<b.expiry()); rows.save(row,row.phase(),true,b.expiry()); return result;
        });
    }
    private static String sealProof(Row row) {
        var j=row.journal();
        return digest(List.of(PROTOCOL,row.binding(),j.files,j.delivered,j.manifest,j.receipt,j.sealedAt));
    }
    @Override public TeamExchange.Seal sealed(Current c,String execution) {
        var row=rows.lock(c.scope(),execution); var b=row.binding(); var j=row.journal();
        check(row.active() && row.phase().equals("STAGED") && b.started>0 && j.sealedAt>=b.started && j.sealedAt<b.expiry()
                && !b.boot.isEmpty() && !b.admission.isEmpty() && !j.receipt.isEmpty() && j.proof.equals(sealProof(row)));
        var v=authorized(c,row,identity(c,row));
        return validate(row,v,j.manifest,null);
    }
    private void unknown(Row row) {
        row.binding().revoke(); rows.save(row,"RECONCILING",true,now()+60000);
    }
    private void release(Row row) {
        if (row.phase().equals("RESERVED")) {
            check(row.binding().started==0); usage.getIfUnique().reconcile(row.scope().billing(),row.execution(),0,true);
        }
        row.binding().revoke();
    }
    private void withdraw(Row row,boolean stopped) {
        check(row.binding().started==0); release(row); rows.save(row,stopped?"WITHDRAWN":"NOT_STARTED",true,now());
    }
    @Override public void reconcile(Current c,String execution) {
        var row=rows.lock(c.scope(),execution); var t=identity(c,row); var b=row.binding();
        check(row.active());
        if (Set.of("STARTED","RECONCILING").contains(row.phase())) {
            if (now()>=b.expiry() || row.phase().equals("RECONCILING")) unknown(row);
            return;
        }
        check(Set.of("CLAIMED","LEASED","RESERVED").contains(row.phase()));
        var proof=online(c,t);
        // Lost readiness is not a failed call. Let the original actor recover without
        // consuming its technical retry or enabling a replacement on lease expiry.
        if (c.run().paused() || !enabled("dispatch-enabled") || proof==null || !declared(proof,c.frozen().plan().template())
                || !b.boot.isEmpty() && !b.boot.equals(boot(proof))) withdraw(row,true);
        else if (now()>=(b.boot.isEmpty()?Math.min(b.workUntil,b.child.hardUntil()):b.expiry())) withdraw(row,false);
    }
    @Override public void cancel(Current c) {
        for (var execution:rows.active(c.scope())) {
            var row=rows.lock(c.scope(),execution);
            release(row); rows.save(row,"CANCELLED",false,now());
        }
    }
}
