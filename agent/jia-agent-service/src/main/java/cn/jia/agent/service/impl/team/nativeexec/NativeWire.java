package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.impl.team.core.TeamJson;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.*;
import cn.jia.agent.team.TeamPlan;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;
import static cn.jia.agent.service.impl.team.nativeexec.NativeAttempts.*;

/** Closed team-node-1 shapes. The v6 schema-2 manifest intentionally has a DIFFERENT preimage. */
final class NativeWire {
    private NativeWire() {}
    static final String PROTOCOL="team-node-1", EVIDENCE="team-evidence-v1.json";
    static final int ITEM=32768, INPUT=262144, OUTPUT=131072;
    static final Map<String,String> LIMITS=Map.of("maxInputBytes","262144","maxOutputBytes","131072","maxDurationMs","30000","maxCostUnits","0");
    static final List<String> ACTIONS=List.of("lease","renew","context","inputs","content","admission","consume","stage","commit","receipt","failure");
    static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static String utf8(byte[] bytes) {
        require(bytes.length>0 && bytes.length<=ITEM);
        try {
            String text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            require(!text.isBlank() && text.indexOf('\0')<0);
            return text;
        } catch (CharacterCodingException bad) { throw invalid(); }
    }
    static boolean safe(String s) { return s!=null && s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}"); }
    static void exact(Map<String,?> m,String... fields) { require(m!=null && m.keySet().equals(Set.of(fields))); }
    @SuppressWarnings("unchecked") static Map<String,Object> map(Object o) {
        if (!(o instanceof Map<?,?>)) throw invalid();
        return (Map<String,Object>)o;
    }
    record Ref(String refId,String kind,String version,String sha256,String byteLength) {}
    record Retained(String port,String deliveryId,String refId,String version,String sha256,String byteLength) {}
    record Input(Ref ref,String mime,String location,byte[] bytes) {
        @Override public String toString() { return "Input[private]"; }
        Map<String,Object> wire() {
            return Map.of("inputRef",ref.refId(),"sourceKind",ref.kind(),"sourceIdentity",Map.of("version",ref.version()),
                    "contentMimeType",mime.split(";",2)[0].toLowerCase(Locale.ROOT),"byteLength",ref.byteLength(),"sha256",ref.sha256());
        }
    }
    record View(List<Input> files,List<Ref> refs,List<Retained> retained,List<String> ports,String inputDigest,String decisionDigest) {
        String commitment() {
            return digest(List.of(inputDigest,decisionDigest,ports,retained,files.stream().map(Input::wire).toList()));
        }
        Input input(String ref) { return files.stream().filter(i->i.ref().refId().equals(ref)).findFirst().orElseThrow(()->missing()); }
        Map<String,Object> context(TeamPlan plan,Binding b) {
            var g=b.child; var a=g.claim(); var n=plan.node(a.nodeId());
            var out=new LinkedHashMap<String,Object>();
            out.put("schema",PROTOCOL); out.put("template",plan.template()); out.put("kind",n.kind()); out.put("nodeId",n.nodeId());
            out.put("actorAgentId",g.actor().agentId()); out.put("workItemId",a.workItemId()); out.put("attemptNo",a.attemptNo());
            out.put("generation",""+g.generation()); out.put("workEpoch",""+g.workEpoch()); out.put("nativeEpoch",""+g.nativeEpoch());
            out.put("bindingDigest",b.digest); out.put("inputDigest",inputDigest); out.put("inputManifest",refs);
            out.put("decisionDigest",decisionDigest); out.put("outputPorts",ports); out.put("retained",retained);
            out.put("expiresAtMs",""+g.hardUntil()); return out;
        }
    }
    static View project(TeamPlan.Node node,List<Input> raw,List<Asset> assets) {
        boolean last="FINAL".equals(node.kind());
        var files=new TreeMap<String,Input>(); var retained=new TreeMap<String,Retained>();
        var ids=new HashSet<String>(); var decisions=new ArrayList<Asset>();
        for (var i:raw) require(files.put(i.ref().refId(),i)==null && node.sources().contains(i.ref().refId()));
        require(files.size()==node.sources().size());
        long size=raw.stream().mapToLong(i->Long.parseLong(i.ref().byteLength())).sum();
        for (var a:assets) {
            byte[] bytes=a.bytes(); utf8(bytes); size+=bytes.length;
            require(safe(a.refId()) && a.version().matches("[1-9][0-9]{0,18}") && Long.parseLong(a.version())>0
                    && Set.of("application/json","text/plain").contains(a.mime()));
            var ref=new Ref(a.refId(),a.kind(),a.version(),hash(bytes),""+bytes.length);
            require(files.put(a.refId(),new Input(ref,a.mime(),"",bytes))==null);
            switch (a.kind()) {
                case "UPSTREAM" -> require(last && ids.add(a.refId()));
                case "RETAINED" -> require(last && safe(a.deliveryId()) && node.outputs().contains(a.port())
                        && retained.put(a.port(),new Retained(a.port(),a.deliveryId(),a.refId(),a.version(),ref.sha256(),ref.byteLength()))==null);
                case "DECISION" -> { require(last && decisions.isEmpty() && "application/json".equals(a.mime())); decisions.add(a); }
                case "INSTRUCTION" -> require("text/plain".equals(a.mime()));
                default -> throw invalid();
            }
        }
        // notice has two distinct upstream cards with the same port.
        require(ids.size()==node.upstream().size() && assets.stream().filter(a->a.kind().equals("UPSTREAM")).map(Asset::port).sorted().toList()
                .equals(node.upstream().stream().map(TeamPlan.Edge::port).sorted().toList()));
        var ports=node.outputs().stream().filter(p->!retained.containsKey(p)).sorted().toList();
        require(!files.isEmpty() && size<=INPUT && !ports.isEmpty());
        var refs=files.values().stream().map(Input::ref).toList();
        String decision=decisions.isEmpty()?digest(List.of()):decisions(decisions.getFirst(),ids);
        return new View(List.copyOf(files.values()),refs,List.copyOf(retained.values()),ports,digest(refs),decision);
    }
    private static String decisions(Asset asset,Set<String> upstream) {
        String data=utf8(asset.bytes()); var rows=read(data,List.class);
        require(!rows.isEmpty() && data.equals(canonical(rows)));
        String previous="";
        for (Object o:rows) {
            var row=map(o); exact(row,"fieldId","value","sourceRefIds");
            previous=field(row,previous,upstream,new HashSet<>());
            require(row.get("value") instanceof String s && !s.isBlank() && s.codePointCount(0,s.length())<=256);
        }
        return digest(rows);
    }
    private static String field(Map<String,Object> row,String previous,Set<String> allowed,Set<String> used) {
        if (!(row.get("fieldId") instanceof String id) || !id.matches("[a-z][a-z0-9_-]{0,39}") || id.compareTo(previous)<=0
                || !(row.get("sourceRefIds") instanceof List<?> refs) || refs.isEmpty()) throw invalid();
        String last="";
        for (Object value:refs) {
            if (!(value instanceof String ref) || !allowed.contains(ref) || ref.compareTo(last)<=0) throw invalid();
            used.add(ref); last=ref;
        }
        return id;
    }
    record Upload(String name,String mime,byte[] bytes,String sha256) {
        @Override public String toString() { return "Upload[private]"; }
    }
    record File(String name,String mime,String encoded,String sha256,int length) {
        @Override public String toString() { return "File[private]"; }
        Map<String,String> artifact(String id) { return Map.of("outputId",id,"sha256",sha256,"byteLength",""+length); }
        byte[] verified() {
            byte[] bytes=Base64.getDecoder().decode(encoded); utf8(bytes);
            check(length==bytes.length && hash(bytes).equals(sha256)); return bytes;
        }
    }
    static final class Journal {
        public SortedSet<String> delivered=new TreeSet<>();
        public Map<String,File> files=new TreeMap<>();
        public String receipt="", manifest="", proof="";
        public long sealedAt;
        @Override public String toString() { return "Journal[private]"; }
    }
    static String outputId(Binding b,String name) {
        return "output_"+digest(Map.of("admissionId",b.admission,"bindingDigest",b.digest,"filename",name));
    }
    private static String filename(String port) {
        return port+(Set.of("card","timeline","shots").contains(port)?".json":".txt");
    }
    static Map<String,String> stage(Binding b,Journal j,View v,String id,Upload u) {
        require(EVIDENCE.equals(u.name()) || v.ports().stream().map(NativeWire::filename).anyMatch(n->n.equals(u.name())));
        require((u.name().endsWith(".json")?"application/json":"text/plain").equals(u.mime()) && outputId(b,u.name()).equals(id));
        utf8(u.bytes()); require(hash(u.bytes()).equals(u.sha256()));
        var file=new File(u.name(),u.mime(),Base64.getEncoder().encodeToString(u.bytes()),u.sha256(),u.bytes().length);
        var prior=j.files.putIfAbsent(id,file); check(prior==null || prior.equals(file));
        require(j.files.values().stream().mapToLong(File::length).sum()<=OUTPUT);
        return Map.of("outputId",id,"sha256",file.sha256(),"byteLength",""+file.length(),"state","STAGED");
    }
    static String manifest(List<Map<String,String>> artifacts,List<Map<String,String>> receipts) {
        var obj=new LinkedHashMap<String,Object>(); obj.put("schemaVersion",2); obj.put("data",null);
        obj.put("effectDependencies",List.of()); obj.put("inputReceipts",receipts);
        obj.put("artifacts",artifacts.stream().map(a->Map.of("outputId",a.get("outputId"),"sha256",a.get("sha256"),
                "byteLength",Long.parseLong(a.get("byteLength")))).toList());
        return "manifest_"+hash(SkillCanonicalJson.write(obj).getBytes(StandardCharsets.UTF_8));
    }
    /** Rebuild the exact original manifest solely from locked, rehashed immutable bytes on recovery. */
    static Seal validate(Row row, View view, String manifestId, Map<String,Object> request) {
        var b=row.binding(); var j=row.journal();
        var outputs=new ArrayList<Asset>(); var artifacts=new ArrayList<Map<String,String>>();
        var expected=new ArrayList<Map<String,String>>();
        check(j.files.size()==view.ports().size()+1 && j.files.values().stream().mapToLong(File::length).sum()<=OUTPUT);
        for (var port:view.ports()) {
            String name=filename(port), id=outputId(b,name); var file=j.files.get(id);
            check(file!=null && name.equals(file.name()) && (name.endsWith(".json")?"application/json":"text/plain").equals(file.mime()));
            outputs.add(new Asset(id,"OUTPUT","1",file.mime(),file.verified(),port,""));
            artifacts.add(file.artifact(id)); var item=new HashMap<>(file.artifact(id)); item.put("port",port); expected.add(item);
        }
        String id=outputId(b,EVIDENCE); var file=j.files.get(id);
        check(file!=null && EVIDENCE.equals(file.name()) && "application/json".equals(file.mime()));
        artifacts.add(file.artifact(id));
        var receipts=view.refs().stream().map(r->Map.of("inputRef",r.refId(),"carrier","local-file","delivery","DELIVERED","sha256",r.sha256())).toList();
        check(manifest(artifacts,receipts).equals(manifestId));
        if (request!=null) {
            exact(request,"data","fence","snapshotSha256","artifacts","inputReceipts","effectDependencies");
            check(request.get("data")==null && List.of().equals(request.get("effectDependencies")) && artifacts.equals(request.get("artifacts"))
                    && receipts.equals(request.get("inputReceipts")) && view.inputDigest().equals(request.get("snapshotSha256")));
        }
        String text=utf8(file.verified()); var evidence=TeamJson.object(text);
        exact(evidence,"admissionId","bindingDigest","inputDigest","usedRefs","decisionDigest","outputs","fieldMap");
        check(text.equals(canonical(evidence)) && b.admission.equals(evidence.get("admissionId")) && b.digest.equals(evidence.get("bindingDigest"))
                && view.inputDigest().equals(evidence.get("inputDigest")) && view.decisionDigest().equals(evidence.get("decisionDigest"))
                && canonical(view.refs()).equals(canonical(evidence.get("usedRefs"))) && expected.equals(evidence.get("outputs")));
        if (!(evidence.get("fieldMap") instanceof List<?> fields) || fields.isEmpty()) throw invalid();
        var allowed=new HashSet<String>(); var used=new HashSet<String>(); String previous="";
        view.refs().forEach(r->allowed.add(r.refId()));
        for (var value:fields) {
            var field=map(value); exact(field,"fieldId","sourceRefIds","decision","reason");
            previous=field(field,previous,allowed,used);
            require(Set.of("KEEP","REPLACE","OMIT").contains(field.get("decision")) && field.get("reason") instanceof String reason && !reason.isBlank());
        }
        for (var ref:view.refs()) if (Set.of("UPSTREAM","SOURCE").contains(ref.kind())) check(used.contains(ref.refId()));
        return new Seal(row.node(),row.work(),row.number(),row.execution(),row.run(),b.digest,view.inputDigest(),view.decisionDigest(),j.receipt,evidence,outputs);
    }
}
