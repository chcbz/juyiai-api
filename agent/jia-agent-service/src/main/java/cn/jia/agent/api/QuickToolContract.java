package cn.jia.agent.api;

import cn.jia.agent.service.SkillCanonicalJson;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static cn.jia.agent.position.PositionSkillException.require;

/** The installed maker asks the running domain for its actual authoring surface. */
final class QuickToolContract {
    private QuickToolContract() {}
    static final List<String> LOCAL = List.of("none", "add", "subtract", "multiply", "divide");
    static final List<String> OUTPUT = List.of("image", "file");
    static Map<String,Object> describe() {return describe(false);}
    static Map<String,Object> describe(boolean taskOrders) {
        return Map.of("version", 1, "localPublishable", LOCAL,
            "task", Map.of("mode", taskOrders?"fixedTask":"draftOnly", "inputs", List.of("text"), "outputs", OUTPUT,
                "required", List.of("agentId", "skillKey", "inputLabel", "delivery", "output", "priceWen")),
            "wechat", Map.of("fileDownload", "hostBridgeOnly", "downloadMaxBytes", 8*1024*1024,
                "saveToAlbum", false, "pickChatFile", false, "pickExistingMaterial", false,
                "return", "sameToolAndOwnedTaskReadOnly"));
    }
    static String document(Object value){
        require(value instanceof Map,400,"INVALID_TOOL_DOCUMENT");var doc=(Map<?,?>)value;
        if("task".equals(doc.get("operation")))return QuickToolContract.taskDraft(doc);
        require(doc.get("operation") instanceof String && QuickToolContract.LOCAL.contains(doc.get("operation")),400,"INVALID_OPERATION");
        var calc=!"none".equals(doc.get("operation"));require(doc.keySet().equals(calc?Set.of("title","description","operation","leftLabel","rightLabel","digits"):Set.of("title","description","operation")),400,"INVALID_FIELDS");
        for(var key:calc?List.of("title","description","leftLabel","rightLabel"):List.of("title","description"))require(doc.get(key) instanceof String s && !s.isBlank() && s.length()<=(key.equals("description")?1200:80),400,"INVALID_TEXT");
        if(calc)require(doc.get("digits") instanceof Integer n && n>=0 && n<=6,400,"INVALID_PRECISION");return SkillCanonicalJson.write(doc);
    }
    static String taskDraft(Map<?,?> doc) {
        require(doc.keySet().equals(Set.of("title","description","operation","agentId","skillKey","inputLabel","delivery","output","priceWen")),400,"INVALID_TASK_TEMPLATE_FIELDS");
        for (var key: List.of("title","description","agentId","skillKey","inputLabel","delivery")) {
            int limit = switch(key) {case "description", "delivery" -> 1200; case "agentId" -> 100; case "skillKey" -> 64; default -> 80;};
            require(doc.get(key) instanceof String s && !s.isBlank() && s.length()<=limit,400,"INVALID_TASK_TEMPLATE_TEXT");
        }
        require(doc.get("output") instanceof String s && OUTPUT.contains(s),400,"INVALID_DELIVERY_TYPE");
        Object price=doc.get("priceWen");
        require((price instanceof Integer || price instanceof Long) && ((Number)price).longValue()>=0 && ((Number)price).longValue()<=9007199254740991L,400,"INVALID_FIXED_PRICE_WEN");
        return SkillCanonicalJson.write(doc);
    }
}
