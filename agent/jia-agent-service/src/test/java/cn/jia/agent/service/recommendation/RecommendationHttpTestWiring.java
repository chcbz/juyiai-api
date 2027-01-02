package cn.jia.agent.service.recommendation;

import cn.jia.agent.api.AssigneeRecommendationController;
import cn.jia.agent.service.*;
import cn.jia.agent.skill.SkillManagementService;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

/** Test-only, caller owns the random cluster and the SQL task fixture. No configured URL or shared index. */
public final class RecommendationHttpTestWiring implements AutoCloseable {
    private final ElasticsearchClient client;
    private final CapabilityIndexWriter writer;
    private final String cluster;
    // Serial cases share a private cluster, not documents. Keep the real mapping and both aliases.
    private final String index = CapabilityIndexWriter.GENERATION + "-fixture-" + java.util.UUID.randomUUID();
    private final TaskFeatureEncoder.Identity id = new TaskFeatureEncoder.Identity("rec-http-fixture","text-embedding-3-small",1024);
    public final AtomicInteger encodes=new AtomicInteger();
    public volatile boolean slowQuery,failQuery;
    private final java.net.URI stats;
    private final java.net.http.HttpClient statsClient=java.net.http.HttpClient.newHttpClient();
    public long openContexts()throws Exception{
        var request=java.net.http.HttpRequest.newBuilder(stats).timeout(Duration.ofSeconds(5)).GET().build();
        var response=statsClient.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());assertEquals(200,response.statusCode());
        var value=new tools.jackson.databind.ObjectMapper().readTree(response.body()).at("/_all/total/search/open_contexts");
        assertTrue(value.isIntegralNumber());return value.asLong();
    }
    private final io.micrometer.observation.ObservationRegistry registry=io.micrometer.observation.ObservationRegistry.create();
    private final java.util.concurrent.ConcurrentMap<String,java.util.concurrent.ConcurrentLinkedQueue<Long>> stages=new java.util.concurrent.ConcurrentHashMap<>();
    public void resetStages(){stages.clear();} // only between completed request windows
    public int reportStages(String temperature,int n,int lanes){
        for(var e:new java.util.TreeMap<>(stages).entrySet()){
            var times=e.getValue().stream().sorted().toList();
            System.out.printf(java.util.Locale.ROOT,"RECOMMEND_STAGE temperature=%s candidates=%d concurrency=%d stage=%s count=%d p95ms=%.3f%n",temperature,n,lanes,e.getKey(),times.size(),times.get((95*times.size()+99)/100-1)/1e6);
        }
        for(String k:List.of("candidate.read.initial","candidate.read.recheck","search.lexical","rank"))assertEquals(30,stages.get(k).size(),k);
        return stages.getOrDefault("feature.encode",new java.util.concurrent.ConcurrentLinkedQueue<>()).size();
    }
    public final AssigneeRecommendationController controller;
    public RecommendationHttpTestWiring(AgentService agents,SkillManagementService skills,RecommendationMaterials materials,AgentTaskRootObservation roots)throws Exception {
        this(agents,skills,materials,roots,text->{
            assertTrue(text.contains("原始文件名: pinned-v1-"));assertFalse(text.contains("unselected-v2"));
            assertFalse(text.contains("private:v"));assertFalse(text.contains("b".repeat(64)));
        });
    }
    public RecommendationHttpTestWiring(AgentService agents,SkillManagementService skills,RecommendationMaterials materials,
            AgentTaskRootObservation roots,java.util.function.Consumer<String> checkQuery)throws Exception {
        int port=Integer.parseInt(System.getProperty("cyf.capabilityEsPort"));
        cluster=System.getProperty("cyf.capabilityEsCluster");
        assertTrue(port>=1024 && port<=65535 && port!=9200 && port!=9300);assertTrue(cluster.matches("cyf-rb-fixture-[a-f0-9]{32}"));
        stats=java.net.URI.create("http://127.0.0.1:"+port+"/"+index+"/_stats/search");
        client=ElasticsearchClient.of(b->b.host("http://127.0.0.1:"+port).useCompression(false));
        try {
            var info=client.info();assertEquals(cluster,info.clusterName());assertEquals("9.3.0",info.version().number());
            assertIndexAbsent();
            try(var mapping=Objects.requireNonNull(getClass().getResourceAsStream("/elasticsearch/agent-capability-evidence-v1.json"))) {
                assertTrue(client.indices().create(b->b.index(index).withJson(mapping)).acknowledged());
            }
            var factory=new DefaultListableBeanFactory();factory.registerSingleton("es",client);var clients=factory.getBeanProvider(ElasticsearchClient.class);writer=new CapabilityIndexWriter(clients);
            var encoder=new TaskFeatureEncoder(){public Identity identity(){return id;}public Vector encode(String text){checkQuery.accept(text);encodes.incrementAndGet();if(slowQuery){try{Thread.sleep(4000);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}if(failQuery)throw new TaskFeatureEncoder.Unavailable();}return vector();}};
            registry.observationConfig().observationHandler(new io.micrometer.observation.ObservationHandler<io.micrometer.observation.Observation.Context>(){
                public boolean supportsContext(io.micrometer.observation.Observation.Context c){return true;}
                public void onStart(io.micrometer.observation.Observation.Context c){c.put("fixtureStart",System.nanoTime());}
                public void onStop(io.micrometer.observation.Observation.Context c){
                    String k=c.getName().replace("cyf.task.recommendation.","").replace("cyf.task.","");
                    for(var tag:c.getLowCardinalityKeyValues())if(List.of("phase","route","path").contains(tag.getKey()))k+="."+tag.getValue();
                    long start=c.get("fixtureStart");stages.computeIfAbsent(k,ignored->new java.util.concurrent.ConcurrentLinkedQueue<>()).add(System.nanoTime()-start);
                }
            });
            var reg=java.util.Optional.of(registry);
            controller=new AssigneeRecommendationController(new AssigneeRecommendationService(agents,skills,materials,new TaskQueryVectors(encoder,256,8,Duration.ofMinutes(10),reg),new CapabilitySearch(clients,reg),roots,reg));
        } catch(Exception|Error failure) {
            // A failed admission or ambiguous creation must never clean up someone else's index.
            try(client; statsClient) { throw failure; }
        }
    }
    /** Real candidate, skill and workspace reads. No documents, embedding transport or shared search. */
    public static ReadOnlyRecommendation offline(AgentTaskRootObservation roots, AgentService agents,
            SkillManagementService skills, RecommendationMaterials materials) {
        var encoder = org.mockito.Mockito.mock(TaskFeatureEncoder.class);
        org.mockito.Mockito.when(encoder.identity()).thenReturn(new TaskFeatureEncoder.Identity("offline","text-embedding-3-small",1024));
        var vectors = new TaskQueryVectors(encoder, 16, 1, Duration.ofMinutes(1));
        var search = new CapabilitySearch(new DefaultListableBeanFactory().getBeanProvider(ElasticsearchClient.class));
        var service = new AssigneeRecommendationService(agents, skills, materials, vectors, search, roots);
        return new ReadOnlyRecommendation(new AssigneeRecommendationController(service),
                () -> org.mockito.Mockito.verify(encoder,org.mockito.Mockito.never()).encode(org.mockito.Mockito.any()));
    }
    /** Real SQL ownership reader and HTTP endpoint; candidate data is an explicit empty fixture. */
    public record ReadOnlyRecommendation(AssigneeRecommendationController controller,Runnable verifyReads) {}
    public static ReadOnlyRecommendation readOnly(AgentTaskRootObservation roots,String taskId){
        var agents=org.mockito.Mockito.mock(AgentService.class);var skills=org.mockito.Mockito.mock(SkillManagementService.class);
        var materials=org.mockito.Mockito.mock(RecommendationMaterials.class);var vectors=org.mockito.Mockito.mock(TaskQueryVectors.class);
        var search=org.mockito.Mockito.mock(CapabilitySearch.class);
        var task=new cn.jia.agent.entity.AgentTaskDTO();task.setTaskVersion("0");task.setStatus("open");task.setTitle("Paused admission read fixture");
        org.mockito.Mockito.when(agents.getTaskRecommendationInputWithinLockedTask(org.mockito.ArgumentMatchers.eq(taskId),org.mockito.ArgumentMatchers.any())).thenReturn(task);
        org.mockito.Mockito.when(agents.listTaskAssigneeCandidates(taskId)).thenReturn(java.util.List.of());
        var service=new AssigneeRecommendationService(agents,skills,materials,vectors,search,roots);
        return new ReadOnlyRecommendation(new AssigneeRecommendationController(service),()->{
            org.mockito.Mockito.verify(agents,org.mockito.Mockito.times(3)).getTaskRecommendationInputWithinLockedTask(org.mockito.ArgumentMatchers.eq(taskId),org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.verify(agents,org.mockito.Mockito.times(2)).listTaskAssigneeCandidates(taskId);
            org.mockito.Mockito.verifyNoMoreInteractions(agents);
            org.mockito.Mockito.verifyNoInteractions(skills,materials,vectors,search);
        });
    }
    private TaskFeatureEncoder.Vector vector(){float[] v=new float[1024];v[0]=1;return new TaskFeatureEncoder.Vector(id,v);}
    public void index(String tenant,String clientId,String owner,String agent,List<String> abilities)throws Exception {
        var docs=CapabilityDocuments.declared(tenant,clientId,owner,agent,abilities,id);assertEquals(abilities.size(),docs.size());for(var citation:docs)writer.publishVector(citation.doc(),vector());
    }
    private volatile boolean enableSkillVectors;
    private final AtomicInteger skillEncodes=new AtomicInteger();

    /** Use the same transaction-aware notifications and node-local sweep as the application. No fixture upsert, forced refresh or handler invocation. */
    public Runnable registerSkillRepair(AnnotationConfigApplicationContext context,SkillCatalogIndexHints hints,
                                        SkillManagementService skills,boolean vectors) {
        enableSkillVectors=vectors;
        context.registerBean(org.springframework.transaction.event.TransactionalEventListenerFactory.class);
        skills.setCapabilityEvents(context);
        var beans=context.getBeanFactory();
        beans.registerSingleton("localCatalog",hints);
        beans.registerSingleton("skills",skills);
        beans.registerSingleton("writer",writer);
        beans.registerSingleton("offlineSkillEncoder",new TaskFeatureEncoder() {
            public Identity identity(){return id;}
            public boolean disabled(){return !enableSkillVectors;}
            public Vector encode(String text){
                assertTrue(enableSkillVectors);
                skillEncodes.incrementAndGet();
                return vector();
            }
        });
        context.register(SkillCapabilityRepair.class);
        return () -> context.getBean(SkillCapabilityRepair.class).onApplicationEvent(null);
    }
    public void awaitScheduledIndex(boolean vectors) throws Exception {
        enableSkillVectors=vectors;
        long deadline=System.nanoTime()+Duration.ofSeconds(45).toNanos();
        while (client.count(b->b.index(index).query(q->q.exists(
                e->e.field(vectors ? "encoded" : "evidence_key")))).count()==0) {
            assertTrue(System.nanoTime()<deadline,"No searchable scheduled skill (vectors="+vectors+")");
            Thread.sleep(250);
        }
        assertEquals(1L,documentCount());
        assertEquals(vectors?1:0,skillEncodes.get());
    }
    /** Wait for the current revision to be searchable, not merely present in a real-time GET.
     * A prior revision can still have a valid vector in the same generation. */
    public void awaitIndexedSkill(String tenant,String clientId,String agent,SkillManagementService skills,int expectedEncodes) throws Exception {
        var docs=CapabilityDocuments.purposes(tenant,clientId,agent,skills.indexableSkillPurposes(tenant,clientId,agent),id);
        assertEquals(1,docs.size());String current=docs.getFirst().doc().id();
        long deadline=System.nanoTime()+Duration.ofSeconds(45).toNanos();
        while(client.count(b->b.index(index).query(q->q.bool(filter->filter
                .filter(f->f.ids(ids->ids.values(current))).filter(f->f.exists(e->e.field("encoded")))))).count()==0) {
            assertTrue(System.nanoTime()<deadline,"Current skill revision was not indexed by the resident queue");
            Thread.sleep(250);
        }
        assertEquals(expectedEncodes,skillEncodes.get());
    }
    public void repairSkill(String tenant,String clientId,String agent,SkillManagementService skills,boolean textOnly)throws Exception {
        var docs=CapabilityDocuments.purposes(tenant,clientId,agent,skills.indexableSkillPurposes(tenant,clientId,agent),id);
        assertEquals(1,docs.size());
        var encoder=org.mockito.Mockito.mock(TaskFeatureEncoder.class);
        org.mockito.Mockito.when(encoder.disabled()).thenReturn(textOnly);
        if(!textOnly)org.mockito.Mockito.when(encoder.encode(docs.getFirst().doc().text())).thenReturn(vector());
        writer.repair(docs,encoder);
        writer.repair(docs,encoder);
        org.mockito.Mockito.verify(encoder,org.mockito.Mockito.times(textOnly?0:1)).encode(org.mockito.ArgumentMatchers.anyString());
        assertEquals(!textOnly,writer.encoded(docs.getFirst().doc()));
    }
    public void indexSkill(String tenant,String clientId,String agent,SkillManagementService skills)throws Exception {
        var docs=CapabilityDocuments.purposes(tenant,clientId,agent,skills.indexableSkillPurposes(tenant,clientId,agent),id);
        assertEquals(1,docs.size());writer.publishVector(docs.getFirst().doc(),vector());
    }
    public long documentCount()throws Exception{return client.count(b->b.index(index)).count();}
    public void refresh()throws Exception{client.indices().refresh(b->b.index(index));}
    private void assertIndexAbsent() throws Exception {
        for(String name:List.of(index, CapabilityIndexWriter.GENERATION, CapabilityIndexWriter.GENERATION+"_write", CapabilitySearch.INDEX))
            assertFalse(client.indices().exists(b->b.index(name)).value(), name);
    }
    @Override public void close() throws Exception {
        try(client; statsClient) {
            assertEquals(cluster, client.info().clusterName());
            assertTrue(client.indices().delete(b->b.index(index)).acknowledged());
            assertIndexAbsent();
            System.out.println("RECOMMEND_INDEX_RELEASED " + index);
        }
    }
}
