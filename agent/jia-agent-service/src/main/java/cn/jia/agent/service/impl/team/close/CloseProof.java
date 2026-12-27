package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamAccess.*;
import java.security.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;

/** Pure checks on a trusted seal. Never interprets text as an instruction or writes partial facts. */
final class CloseProof {
    private CloseProof() {}
    static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static String text(byte[] bytes) {
        String value=new String(bytes,UTF_8);
        require(bytes.length<=32768 && !value.isBlank() && !value.contains("\0") && Arrays.equals(bytes,value.getBytes(UTF_8)));
        return value;
    }
    private static List<?> array(String data) {
        Object value=object("{\"rows\":"+data+"}").get("rows");
        if (!(value instanceof List<?> rows) || rows.isEmpty()) throw invalid();
        return rows;
    }
    private static String string(Map<?,?> row,String name) {
        if (!(row.get(name) instanceof String s) || s.isBlank() || s.contains("\0")) throw invalid();
        return s;
    }
    private static int number(Map<?,?> row,String name) {
        if (!(row.get(name) instanceof Integer n) || n<0) throw invalid();
        return n;
    }
    static void timeline(String data) {
        int cursor=0;
        for (Object item:array(data)) {
            if (!(item instanceof Map<?,?> row) || row.size()!=4) throw invalid();
            int end=number(row,"endMs");
            require(cursor==number(row,"startMs") && end>cursor && end<=30000);
            string(row,"visual"); string(row,"caption"); cursor=end;
        }
        require(cursor==30000);
    }
    record Fact(String field,String value,String kind,String source) {}
    static List<Fact> card(Asset asset,TeamPlan.Source source) {
        var rows=array(text(asset.bytes())); require(rows.size()<=32);
        var result=new ArrayList<Fact>(); var seen=new HashSet<String>();
        for (Object item:rows) {
            if (!(item instanceof Map<?,?> row) || row.size()!=6) throw invalid();
            String field=string(row,"fieldId"), value=string(row,"value"), kind=string(row,"kind");
            int start=number(row,"startByte"), end=number(row,"endByte");
            require(seen.add(field) && field.matches("[a-z][a-z0-9_-]{0,39}") && value.codePointCount(0,value.length())<=256
                    && source.slot().equals(row.get("refId")) && end<=source.byteLength() && end-start==value.getBytes(UTF_8).length
                    && ("base".equals(source.slot())?Set.of("BASE","TENTATIVE"):Set.of("CONFIRMED","TENTATIVE","ADDITION")).contains(kind));
            result.add(new Fact(field,value,kind,asset.refId()));
        }
        return result;
    }
    record Choice(String fieldId,String value,List<String> sourceRefIds) {}
    record Notice(Map<String,List<Fact>> facts,String digest) {
        private static List<String> values(List<Fact> rows) {
            return rows.stream().map(Fact::value).distinct().sorted(UTF8).toList();
        }
        private static List<String> refs(List<Fact> rows) { return rows.stream().map(Fact::source).sorted().toList(); }
        private static String fixed(List<Fact> rows) {
            if (rows.stream().anyMatch(f->"TENTATIVE".equals(f.kind()))) return null;
            var explicit=values(rows.stream().filter(f->!"BASE".equals(f.kind())).toList());
            var options=explicit.isEmpty()?values(rows):explicit;
            return options.size()==1?options.getFirst():null;
        }
        List<Field> fields() {
            var fields=new ArrayList<Field>();
            facts.forEach((key,rows)->{
                if (fixed(rows)!=null) return;
                var options=new ArrayList<Option>();
                for (String value:values(rows)) options.add(new Option("v"+options.size(),value));
                fields.add(new Field(key,key,options));
            });
            return fields;
        }
        List<Choice> resolve(Map<String,String> choices) {
            var fields=fields(); var result=new ArrayList<Choice>();
            if (choices.size()!=fields.size()) throw stale();
            for (var f:fields) {
                var o=f.options().stream().filter(v->v.optionId().equals(choices.get(f.fieldId()))).findFirst().orElseThrow(TeamFailure::stale);
                result.add(new Choice(f.fieldId(),o.label(),refs(facts.get(f.fieldId()))));
            }
            return result;
        }
        void validate(String notice,String basis,List<Choice> choices,Map<String,Map<?,?>> fields) {
            require(notice.codePointCount(0,notice.length())<=120 && fields.keySet().equals(facts.keySet()));
            facts.forEach((key,rows)->{
                String expected=choices.stream().filter(v->key.equals(v.fieldId())).map(Choice::value).findFirst().orElseGet(()->fixed(rows));
                var field=fields.get(key);
                boolean replaced=rows.stream().anyMatch(v->"BASE".equals(v.kind()) && !v.value().equals(expected));
                require(expected!=null && notice.contains(expected) && basis.contains(expected) && refs(rows).equals(field.get("sourceRefIds"))
                        && (replaced?"REPLACE":"KEEP").equals(field.get("decision")));
                for (var row:rows) if (!expected.contains(row.value())) require(!notice.contains(row.value()));
            });
        }
    }
    static Notice notice(TeamPlan plan,List<Asset> cards) {
        var facts=new TreeMap<String,List<Fact>>(); var versions=new ArrayList<Object>();
        var edges=sink(plan).upstream(); require(cards.size()==edges.size());
        for (int i=0;i<edges.size();i++) {
            var asset=cards.get(i); var n=plan.node(edges.get(i).nodeId());
            versions.add(List.of(n.nodeId(),asset.refId(),asset.version(),sha(asset.bytes())));
            for (var f:card(asset,source(plan,n))) facts.computeIfAbsent(f.field(),k->new ArrayList<>()).add(f);
        }
        return new Notice(facts,digest(versions));
    }
    static TeamPlan.Node sink(TeamPlan plan) { return plan.nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow(); }
    private static TeamPlan.Source source(TeamPlan plan,TeamPlan.Node node) {
        return plan.sources().stream().filter(s->node.sources().contains(s.slot())).findFirst().orElseThrow();
    }
    static void verify(TeamPlan plan,Seal seal,List<Asset> inputs,List<Choice> decisions) {
        var node=plan.node(seal.nodeId()); var evidence=seal.evidence();
        var refs=new TreeMap<String,Map<String,String>>(); var kept=new TreeSet<String>();
        for (var src:plan.sources()) if (node.sources().contains(src.slot())) refs.put(src.slot(),Map.of("refId",src.slot(),"kind","SOURCE",
                "version",src.version(),"sha256",src.sha256(),"byteLength",""+src.byteLength()));
        for (var a:inputs) {
            if ("RETAINED".equals(a.kind())) require(node.outputs().contains(a.port()) && kept.add(a.port()));
            require(refs.put(a.refId(),Map.of("refId",a.refId(),"kind",a.kind(),"version",a.version(),"sha256",sha(a.bytes()),"byteLength",""+a.bytes().length))==null);
        }
        var used=List.copyOf(refs.values());
        require(used.equals(evidence.get("usedRefs")) && digest(used).equals(seal.inputDigest()) && digest(decisions).equals(seal.decisionDigest())
                && seal.bindingDigest().equals(evidence.get("bindingDigest")) && seal.inputDigest().equals(evidence.get("inputDigest"))
                && seal.decisionDigest().equals(evidence.get("decisionDigest")) && TeamPlan.id(seal.receiptId()));
        var outputs=new TreeMap<String,String>(); var ports=new ArrayList<Object>(); var ids=new HashSet<String>();
        for (var a:seal.outputs()) {
            String data=text(a.bytes()); String port=a.port();
            boolean json=Set.of("card","timeline","shots").contains(port);
            require((json?"application/json":"text/plain").equals(a.mime()) && ids.add(a.refId()) && !refs.containsKey(a.refId())
                    && outputs.put(port,data)==null && !kept.contains(port));
            if (Set.of("timeline","shots").contains(port)) timeline(data);
            ports.add(Map.of("port",port,"outputId",a.refId(),"sha256",sha(a.bytes()),"byteLength",""+a.bytes().length));
        }
        require(!ports.isEmpty() && ports.equals(evidence.get("outputs")) && node.outputs().stream().filter(p->!kept.contains(p)).toList().equals(List.copyOf(outputs.keySet())));
        var fields=new TreeMap<String,Map<?,?>>(); var cited=new HashSet<String>();
        if (!(evidence.get("fieldMap") instanceof List<?> rows)) throw invalid();
        for (Object item:rows) {
            if (!(item instanceof Map<?,?> row) || !(row.get("sourceRefIds") instanceof List<?> sources)) throw invalid();
            require(!sources.isEmpty() && refs.keySet().containsAll(sources) && fields.put(string(row,"fieldId"),row)==null
                    && Set.of("KEEP","REPLACE","OMIT").contains(string(row,"decision")));
            string(row,"reason"); sources.forEach(v->cited.add((String)v));
        }
        var upstream=inputs.stream().filter(a->"UPSTREAM".equals(a.kind())).toList();
        require(cited.containsAll(node.sources()) && upstream.stream().allMatch(a->cited.contains(a.refId())));
        if ("notice:1".equals(plan.template())) {
            if ("WORK".equals(node.kind())) {
                var facts=card(seal.outputs().getFirst(),source(plan,node));
                require(facts.size()==fields.size() && facts.stream().allMatch(f->fields.containsKey(f.field())
                        && node.sources().equals(fields.get(f.field()).get("sourceRefIds")) && "KEEP".equals(fields.get(f.field()).get("decision"))));
            } else notice(plan,upstream).validate(outputs.get("notice"),outputs.get("basis"),decisions,fields);
        }
    }
}
