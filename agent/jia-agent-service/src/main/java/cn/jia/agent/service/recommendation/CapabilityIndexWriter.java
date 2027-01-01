package cn.jia.agent.service.recommendation;

import cn.jia.agent.service.TaskFeatureEncoder.Vector;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashMap;
import java.util.List;

/** Background repair writes to the fixed physical generation, not a re-resolved alias.
 * No automatic index creation, refresh, or mutation of chat-memory data. */
@Component
final class CapabilityIndexWriter {
    static final String GENERATION = "agent_capability_evidence_v1";
    private final ObjectProvider<ElasticsearchClient> clients;
    CapabilityIndexWriter(ObjectProvider<ElasticsearchClient> clients) { this.clients = clients; }
    private static Map<String,Object> source(CapabilityDocuments.Doc d) {
        return Map.of("partition",d.partition(),"agent_id",d.agentId(),"evidence_key",d.evidenceKey(),
                "fact_digest",d.factDigest(),"text",d.text(),"text_sha256",d.textSha256(),
                "provider_version",d.embedding().providerConfigVersion(),"model",d.embedding().model(),
                "dimensions",d.embedding().dimensions(),"template_version",d.templateVersion());
    }
    void publishText(CapabilityDocuments.Doc doc) throws IOException {
        // require_alias protects against ES auto-creating an unmapped physical index if provisioning was skipped.
        // The generation-specific write alias is provisioned once and must not be retargeted.
        try {
            clients.getObject().index(b -> b.index(GENERATION+"_write").requireAlias(true).id(doc.id())
                    .opType(OpType.Create).document(source(doc)));
        } catch (ElasticsearchException e) {
            if (e.status() != 409 || !"version_conflict_engine_exception".equals(e.error().type())) throw e;
        }
    }
    void repair(java.util.List<CapabilityDocuments.Citation> docs,cn.jia.agent.service.TaskFeatureEncoder encoder) throws IOException {
        // Publish all lexical documents first. Failure of the first encoding must not hide later keywords.
        // A deliberately text-only provider has no vector work to retry. Never mark text as encoded.
        boolean requireVector=!encoder.disabled();
        var missing=new java.util.ArrayList<CapabilityDocuments.Doc>();
        for (int start = 0; start < docs.size(); start += 128) {
            var batch = docs.subList(start, Math.min(docs.size(), start + 128));
            var indexed = indexedDocuments(batch.stream().map(c -> c.doc().id()).toList());
            for (var citation : batch) {
                var doc = citation.doc();
                var state = indexed.get(doc.id());
                if (state == null) publishText(doc);
                if (requireVector && state != Indexed.ENCODED) missing.add(doc);
            }
        }
        for(var doc:missing)publishVector(doc,encoder.encode(doc.text()));
    }
    enum Indexed { TEXT, ENCODED }
    // Content-addressed text survives a failed encoding. Retry only the missing vector,
    // not a conflicting create for every document that was already published.
    // A failed item is not a missing vector. Let the durable job retry instead of re-encoding it.
    Map<String,Indexed> indexedDocuments(List<String> ids) throws IOException {
        var items = clients.getObject().mget(b -> b.index(GENERATION + "_write")
                .ids(ids).sourceIncludes("encoded"), Map.class).docs();
        if (items.size() != ids.size()) throw new IOException("Incomplete capability multi-get");
        var indexed = new HashMap<String,Indexed>();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            if (!item.isResult() || !ids.get(i).equals(item.result().id())) {
                throw new IOException("Failed or misaligned capability multi-get item");
            }
            var row = item.result();
            if (row.found()) {
                boolean encoded = row.source() != null && Boolean.TRUE.equals(row.source().get("encoded"));
                indexed.put(row.id(), encoded ? Indexed.ENCODED : Indexed.TEXT);
            }
        }
        return indexed;
    }
    boolean encoded(CapabilityDocuments.Doc doc) throws IOException {
        // Dense vectors may be excluded from ES _source. Atomically store a small completion marker with the vector.
        var r=clients.getObject().get(g->g.index(GENERATION+"_write").id(doc.id()).sourceIncludes("encoded"),Map.class);
        return r.found()&&r.source()!=null&&Boolean.TRUE.equals(r.source().get("encoded"));
    }
    void publishVector(CapabilityDocuments.Doc doc, Vector result) throws IOException {
        if (!doc.embedding().equals(result.identity())) throw new IllegalArgumentException("wrong capability encoding generation");
        var source = new LinkedHashMap<>(source(doc)); source.put("vector",result.values()); source.put("encoded",true);
        clients.getObject().index(b -> b.index(GENERATION+"_write").requireAlias(true).id(doc.id()).document(source));
    }
}
