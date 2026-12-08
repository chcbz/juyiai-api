package cn.jia.agent.api;

import cn.jia.agent.service.SkillCanonicalJson;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static cn.jia.agent.position.PositionSkillException.require;

/** The installed maker asks the running domain for its actual authoring surface. */
final class QuickToolContract {
    private QuickToolContract() {}
    static final List<String> LOCAL = List.of("code");
    static final List<String> OUTPUT = List.of("image", "file");
    static Map<String,Object> describe() {return describe(false);}
    static Map<String,Object> describe(boolean taskOrders) {
        return Map.of("version", 1, "localPublishable", LOCAL,
            "codeBundle", Map.of("version",1,"files",List.of("index.html","style.css","main.js"),"capabilities",List.of(),"taskCapabilities",taskOrders?List.of("tasks.submit","tasks.watch","tasks.newRound","outputs.readPreview","outputs.download","materials.pick","materials.watch","materials.readThumbnail"):List.of()),
            "task", Map.of("mode", taskOrders?"fixedTask":"draftOnly", "inputs", List.of("text"), "outputs", OUTPUT,
                "acceptanceMode", Map.of("default","manual","values",List.of("manual","auto"),"auto","Server accepts the ordered result; preview when ready and enable download only for state.downloadableOutputIds."),
                "newRound", "On a real click after ready or failed, await juyi.tasks.newRound() to edit again. Does not place or cancel an order. Only a later explicit submit starts a fresh order. Retains confirmed materials from this page session.",
                "required", List.of("agentId", "skillKey", "inputLabel", "delivery", "output", "priceWen", "files")),
            "wechat", Map.of("fileDownload", "hostBridgeOnly", "downloadMaxBytes", 8*1024*1024,
                "saveToAlbum", false, "pickChatFile", taskOrders, "pickExistingMaterial", taskOrders, "selection", "hostConfirmedVersions", "materialsSdk", "pick({text}) opens the host picker on click. watch(callback) emits the confirmed selection as [{id}] and returns unsubscribe. readThumbnail(id) returns a resized PNG Blob for supported images; optional, render in author HTML, revoke object URLs. Never receives original files.",
                "return", "sameToolAndOwnedTaskReadOnly"));
    }
    static String document(Object value){
        require(value instanceof Map,400,"INVALID_TOOL_DOCUMENT");var doc=(Map<?,?>)value;
        if("task".equals(doc.get("operation")))return QuickToolContract.taskDraft(doc);
        require(doc.get("operation") instanceof String && QuickToolContract.LOCAL.contains(doc.get("operation")),400,"INVALID_OPERATION");
        require(doc.keySet().equals(Set.of("title","description","operation","files")),400,"INVALID_FIELDS");
        require(doc.get("title") instanceof String t && !t.isBlank() && t.length()<=80 && doc.get("description") instanceof String d && !d.isBlank() && d.length()<=1200,400,"INVALID_TEXT");
        validateFiles(doc);
        return SkillCanonicalJson.write(doc);
    }
    static void validateFiles(Map<?,?> doc) {
            require(doc.get("files") instanceof Map<?,?> f && f.keySet().equals(Set.of("index.html","style.css","main.js")) && f.values().stream().allMatch(v -> v instanceof String),400,"INVALID_TOOL_FILES");
            var files=(Map<?,?>)doc.get("files");
            require(!((String)files.get("index.html")).isBlank() && files.values().stream().mapToLong(v -> ((String)v).getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum()<=32768,400,"INVALID_TOOL_SOURCE_SIZE");
    }
    static String acceptanceMode(Map<?,?> doc){
        if(!doc.containsKey("acceptanceMode"))return "manual";
        var value=doc.get("acceptanceMode");
        require("manual".equals(value)||"auto".equals(value),400,"INVALID_ACCEPTANCE_MODE");
        return (String)value;
    }
    static String taskDraft(Map<?,?> doc) {
        var keys=Set.of("title","description","operation","agentId","skillKey","inputLabel","delivery","output","priceWen","files");
        validateFiles(doc);
        var actual=new java.util.HashSet<>(doc.keySet());actual.remove("acceptanceMode");
        acceptanceMode(doc);
        require(actual.equals(keys),400,"INVALID_TASK_TEMPLATE_FIELDS");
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
