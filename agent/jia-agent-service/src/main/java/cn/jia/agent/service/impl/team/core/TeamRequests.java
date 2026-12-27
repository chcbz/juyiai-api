package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamPlan;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

/** All new public commands are closed objects; the returned structure is the idempotency payload. */
public final class TeamRequests {
    private TeamRequests() {}
    public static final Set<String> OPERATIONS = Set.of("PREVIEW", "CONFIRM", "CONTROL", "ANSWER", "MANDATE",
            "MANDATE_PREVIEW", "REVOKE", "SWAP_PREVIEW", "SWAP_CONFIRM");
    public static Map<String,Object> parse(String op, Map<String,Object> raw) {
        var m = new LinkedHashMap<>(raw);
        switch (op) {
            case "PREVIEW", "MANDATE", "MANDATE_PREVIEW" -> {
                if (op.equals("PREVIEW")) {
                    fields(m, "taskVersion requirementRevision goals sources mode replacementPolicy", "template preferences");
                    require(Set.of("MANUAL", "RECOMMENDED").contains(text(m,"mode")));
                    if (m.containsKey("template")) text(m,"template");
                    if (m.containsKey("preferences")) assignments(m,"preferences",0,8,true);
                    if (m.get("mode").equals("MANUAL")) require(m.containsKey("preferences"));
                } else {
                    fields(m,"taskVersion requirementRevision goals sources templateIds leadId allowedCandidates maxMembers maxTotalWen expiresAtMs feeRevision replacementPolicy"
                            + (op.equals("MANDATE") ? " scopeDigest" : ""), "");
                    if (op.equals("MANDATE")) hash(m,"scopeDigest");
                    strings(m,"templateIds",1,8);
                    text(m,"leadId"); text(m,"feeRevision");
                    small(m,"maxMembers",2,8);
                    positive(m,"maxTotalWen"); positive(m,"expiresAtMs");
                    rows(m,"allowedCandidates",2,64,"template slot agentId","template slot agentId");
                }
                version(m);
                strings(m,"goals",1,8);
                rows(m,"sources",1,2,"slot fileId version sha256","slot");
                for (var source : items(m,"sources")) { positive(source,"version"); hash(source,"sha256"); }
                var policy = new LinkedHashMap<>(map(m.get("replacementPolicy")));
                fields(policy,"enabled lockedSlots alternates maxChanges expiresAtMs","");
                require(policy.get("enabled") instanceof Boolean);
                boolean enabled = Boolean.TRUE.equals(policy.get("enabled"));
                small(policy,"maxChanges",enabled ? 1 : 0,enabled ? 100 : 0);
                decimal(policy,"expiresAtMs");
                strings(policy,"lockedSlots",0,8);
                assignments(policy,"alternates",enabled ? 1 : 0,enabled ? 64 : 0,false);
                m.put("replacementPolicy", Map.copyOf(policy));
            }
            case "CONFIRM" -> {
                fields(m,"taskVersion requirementRevision planId planDigest quoteId assignments","");
                version(m); text(m,"planId"); hash(m,"planDigest"); text(m,"quoteId");
                assignments(m,"assignments",2,8,true);
            }
            case "CONTROL" -> {
                String action=text(m,"action");
                require(Set.of("PAUSE_NEW","RESUME","DISABLE_REPLACEMENT","RECOVER_FAILED").contains(action));
                boolean recovery=action.equals("RECOVER_FAILED");
                fields(m,"planId generation controlVersion action"+(recovery?" targetNodeIds":""),"");
                control(m);
                if (recovery) strings(m,"targetNodeIds",1,24);
            }
            case "ANSWER" -> {
                fields(m,"planId generation controlVersion questionId basisDigest choices","");
                control(m); text(m,"questionId"); hash(m,"basisDigest");
                rows(m,"choices",1,64,"fieldId optionId","fieldId");
            }
            case "REVOKE" -> { fields(m,"mandateVersion",""); positive(m,"mandateVersion"); }
            case "SWAP_PREVIEW", "SWAP_CONFIRM" -> {
                boolean preview=op.equals("SWAP_PREVIEW");
                fields(m,"planId generation controlVersion assignmentRevision "+(preview?"targets":"changeId changeDigest"),"");
                control(m); positive(m,"assignmentRevision");
                if (preview) assignments(m,"targets",1,8,true);
                else { text(m,"changeId"); hash(m,"changeDigest"); }
            }
            default -> throw invalid();
        }
        return Map.copyOf(m);
    }
    private static void control(Map<String,Object> m) { text(m,"planId"); positive(m,"generation"); positive(m,"controlVersion"); }
    private static void version(Map<String,Object> m) { decimal(m,"taskVersion"); positive(m,"requirementRevision"); }
    private static void fields(Map<String,Object> m, String required, String optional) {
        var keys = new HashSet<>(List.of(required.split(" ")));
        require(m.keySet().containsAll(keys));
        if (!optional.isEmpty()) keys.addAll(List.of(optional.split(" ")));
        require(keys.containsAll(m.keySet()));
    }
    public static String text(Map<String,?> m, String key) {
        if (!(m.get(key) instanceof String s) || !TeamPlan.id(s)) throw invalid();
        return s;
    }
    private static void hash(Map<String,Object> m, String key) { require(text(m,key).matches("[0-9a-f]{64}")); }
    public static long decimal(Map<String,?> m, String key) {
        String value = text(m,key);
        require(value.matches("0|[1-9][0-9]{0,18}"));
        try { return Long.parseLong(value); } catch (NumberFormatException overflow) { throw invalid(); }
    }
    private static void positive(Map<String,Object> m, String key) { require(decimal(m,key)>0); }
    private static void small(Map<String,Object> m, String key, int min, int max) {
        require(m.get(key) instanceof Integer i && i >= min && i <= max);
    }
    private static List<?> list(Map<String,Object> m,String key,int min,int max) {
        if (!(m.get(key) instanceof List<?> l) || l.size()<min || l.size()>max) throw invalid();
        return l;
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> map(Object o) {
        if (!(o instanceof Map<?,?>)) throw invalid();
        return (Map<String,Object>)o;
    }
    @SuppressWarnings("unchecked") public static List<Map<String,Object>> items(Map<String,Object> m,String key) {
        return (List<Map<String,Object>>)m.getOrDefault(key,List.of());
    }
    @SuppressWarnings("unchecked") public static List<String> names(Map<String,Object> m,String key) {
        return (List<String>)m.get(key);
    }
    private static void strings(Map<String,Object> m,String key,int min,int max) {
        var sorted=new TreeSet<String>(TeamJson.UTF8);
        for (Object value:list(m,key,min,max)) require(value instanceof String s && TeamPlan.id(s) && sorted.add(s));
        m.put(key,List.copyOf(sorted));
    }
    private static void assignments(Map<String,Object> m,String key,int min,int max,boolean uniqueSlot) {
        rows(m,key,min,max,"slot agentId",uniqueSlot?"slot":"slot agentId");
    }
    private static void rows(Map<String,Object> m,String key,int min,int max,String keys,String sort) {
        var sorted=new TreeMap<String,Map<String,Object>>(TeamJson.UTF8);
        for (Object item:list(m,key,min,max)) {
            var row=map(item); fields(row,keys,"");
            for (String k:keys.split(" ")) text(row,k);
            var identity=new StringJoiner("\0");
            for (String k:sort.split(" ")) identity.add(text(row,k));
            require(sorted.put(identity.toString(),Map.copyOf(row))==null);
        }
        m.put(key,List.copyOf(sorted.values()));
    }
}
