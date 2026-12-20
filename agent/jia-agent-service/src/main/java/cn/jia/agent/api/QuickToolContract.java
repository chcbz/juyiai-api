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
    private static final String GENERIC_FILE = "application/octet-stream";
    // Formats supported by both the native artifact collector and the attachment download.
    // Do not let authored templates select arbitrary/active response content types.
    private static final List<String> FILE_MIME_TYPES = List.of(GENERIC_FILE, "application/pdf", "text/plain",
            "text/markdown", "application/json", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation");
    static Map<String,Object> describe() {return describe(false);}
    static Map<String,Object> describe(boolean taskOrders) {return describe(taskOrders,Map.of(),List.of());}
    static Map<String,Object> describe(boolean taskOrders, Map<String,String> operations,List<String> fileOperations) {
        var modes=operations.isEmpty()?List.of("agent","program"):List.of("agent","program","capability");
        return Map.of("version", 1, "localPublishable", LOCAL,
            "execution",Map.of("code","frontend", "task",taskOrders?modes:List.of(),
                "directOperations",taskOrders?operations:Map.of(),
                "directFileOperations",taskOrders?fileOperations:List.of(),
                "capability","Only listed operations: {mode:capability,operation:<id>,arguments:{prompt:'$input.text'}}. One raw text. For directFileOperations add file:'$input.file' to arguments and submit exactly one authorized original. Otherwise no files. No schedule, rewriting or review. One file with the listed MIME. Requires the approved installed skill.",
                "program","execution:{mode:program,language:python|node,entry:main.py|main.mjs,source:string}. Offline, UTF-8 JSON stdin {text,files:[{path,contentMimeType}]}, one raw file on stdout, 8 MiB max. No shell, network or package installation. No schedules."),
            "codeBundle", Map.of("version",1,"files",List.of("index.html","style.css","main.js"),"capabilities",List.of(),"taskCapabilities",taskOrders?List.of("tasks.submit","tasks.watch","tasks.newRound","outputs.readPreview","outputs.download","materials.pick","materials.watch","materials.readThumbnail"):List.of()),
            "task", Map.of("mode", taskOrders?"fixedTask":"draftOnly", "inputs", List.of("text"), "outputs", OUTPUT,
                "watch", "juyi.tasks.watch(callback) keeps status. Optional state.hostUi={title:true,elapsed:true,history:true}: do not duplicate the indicated host UI. state.historyInputs:boolean, when true, materials.watch provides read-only historical handles for authorized original versions; readThumbnail only, never reuse as a new order. For a confirmed current order, optional fields: phase (QUEUED, RUNNING, WAITING_PROVIDER, RESULT_READY, ACCEPTING, ACCEPTED, ACCEPT_FAILED, FAILED, CANCELLED), connection (connecting, connected, reconnecting, unavailable), timing {createdAt,serverTime} (Unix ms snapshot only when known), canLeave (only true means recoverable from tool home history under this account and publication). Never invent progress or timing. These hints grant neither download nor payment authority. Design the tool's own waiting and result experience; returning must not submit.",
                "outputMimeType", Map.of("optional", true, "appliesTo", "file", "default", GENERIC_FILE, "values", FILE_MIME_TYPES),
                "acceptanceMode", Map.of("default","manual","values",List.of("manual","auto"),"auto","Server accepts the ordered result; preview when ready and enable download only for state.downloadableOutputIds."),
                "schedule", "Optional schedulePersona (bound role for scheduled runs), 0 wen, auto, text/plain or text/markdown. For a dual-mode agent tool explicitly add executionModes:[immediate,scheduled] with schedulePersona, no resultSkill and one self-contained text input (no attachment or interactive dependency). Keep the working immediate task UI in files. Scheduled runs receive input,period,from,until; never put timing or consent in authored scripts. Without executionModes, schedulePersona means schedule only. For schedule only, the host renders one form from title, description and inputLabel, including timing, preview and explicit consent. Do not implement schedule controls, collect credentials or call browser SDK methods. Declare resultSkill=message-send for text delivery or resultSkill=bilibili-publish for owner-authorized video creation, public submission and verified link delivery (requires a runtime-bound account and separate publication consent; never ask for a MID); the host then collects channel (EMAIL/WECHAT) and account for that task step before acceptance. Keep the required files for compatibility (nonblank static index.html, empty style.css and main.js); they do not execute for scheduled tools. Delivery receives input,period,from,until only.",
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
        var keys=new java.util.HashSet<>(doc.keySet());
        if(keys.remove("execution"))require(Map.of("mode","frontend").equals(doc.get("execution")),400,"INVALID_TOOL_EXECUTION");
        require(keys.equals(Set.of("title","description","operation","files")),400,"INVALID_FIELDS");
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
    static String outputMimeType(Map<?,?> doc) {
        boolean image = "image".equals(doc.get("output"));
        if (!doc.containsKey("outputMimeType")) return image ? "image/png" : GENERIC_FILE;
        var value = doc.get("outputMimeType");
        require("file".equals(doc.get("output")) && value instanceof String mime && FILE_MIME_TYPES.contains(mime),
                400, "INVALID_TOOL_OUTPUT_MIME_TYPE");
        return (String)value;
    }
    // Flatten only the supported mappings into sealed order terms, never evaluate expressions.
    static Map<String,String> fixedExecution(Map<?,?> doc){
        if(doc.get("execution") instanceof Map<?,?> c && "capability".equals(c.get("mode"))){
            require(!doc.containsKey("schedulePersona") && !doc.containsKey("resultSkill")
                && c.keySet().equals(Set.of("mode","operation","arguments"))
                && c.get("operation") instanceof String id && id.matches("[a-z][a-z0-9_.-]{0,99}")
                && (Map.of("prompt","$input.text").equals(c.get("arguments"))
                    || Map.of("prompt","$input.text","file","$input.file").equals(c.get("arguments"))),400,"INVALID_TOOL_EXECUTION");
            if(((Map<?,?>)c.get("arguments")).containsKey("file"))
                return Map.of("mode","capability","operation",(String)c.get("operation"),"input","file");
            return Map.of("mode","capability","operation",(String)c.get("operation"));
        }
        return program(doc);
    }
    static Map<String,String> program(Map<?,?> doc){
        if(!doc.containsKey("execution") || Map.of("mode","agent").equals(doc.get("execution")))return null;
        require(!doc.containsKey("schedulePersona") && doc.get("execution") instanceof Map<?,?> config
                && config.keySet().equals(Set.of("mode","language","entry","source")) && "program".equals(config.get("mode"))
                && (("python".equals(config.get("language")) && "main.py".equals(config.get("entry")))
                    || ("node".equals(config.get("language")) && "main.mjs".equals(config.get("entry"))))
                && config.get("source") instanceof String source && !source.isBlank() && source.indexOf(0)<0
                && source.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=32768,400,"INVALID_TOOL_EXECUTION");
        var config=(Map<?,?>)doc.get("execution");
        return Map.of("mode","program","language",(String)config.get("language"),"entry",(String)config.get("entry"),"source",(String)config.get("source"));
    }
    static String taskDraft(Map<?,?> doc) { return taskDraft(doc,false); }
    // A seed is inert data inside an idea. Never accepted by document() for execution/publication.
    static String taskDraft(Map<?,?> doc,boolean seed) {
        var keys=Set.of("title","description","operation","agentId","skillKey","inputLabel","delivery","output","priceWen","files");
        if(seed){
            require("task".equals(doc.get("operation")) && !doc.containsKey("execution"),400,"INVALID_TASK_TEMPLATE_FIELDS");
            keys=new java.util.HashSet<>(keys);
            keys.removeAll(List.of("agentId","skillKey"));
        }
        validateFiles(doc);
        var actual=new java.util.HashSet<>(doc.keySet());actual.remove("acceptanceMode");actual.remove("outputMimeType");
        if(actual.remove("execution"))fixedExecution(doc);
        // The dual capability is opt-in. Preserve both legacy document shapes without
        // inferring permission from the price, executor or contents of the bundle.
        if(actual.remove("executionModes")) {
            require(!seed && List.of("immediate","scheduled").equals(doc.get("executionModes"))
                    && doc.containsKey("schedulePersona") && !doc.containsKey("resultSkill"),
                    400,"INVALID_TOOL_EXECUTION_MODES");
        }
        if(actual.remove("schedulePersona")) {
            if(actual.remove("resultSkill"))require("message-send".equals(doc.get("resultSkill")) || "bilibili-publish".equals(doc.get("resultSkill")),400,"INVALID_RESULT_SKILL");
            require(doc.get("schedulePersona") instanceof String persona && !persona.isBlank() && persona.length()<=64
                    && persona.equals(persona.strip()) && "auto".equals(acceptanceMode(doc))
                    && "0".equals(String.valueOf(doc.get("priceWen")))
                    && Set.of("text/plain","text/markdown").contains(outputMimeType(doc)),400,"INVALID_SCHEDULE_TOOL");
        }
        acceptanceMode(doc);
        require(actual.equals(keys),400,"INVALID_TASK_TEMPLATE_FIELDS");
        for (var key: List.of("title","description","agentId","skillKey","inputLabel","delivery")) {
            if(!keys.contains(key))continue;
            int limit = switch(key) {case "description", "delivery" -> 1200; case "agentId" -> 100; case "skillKey" -> 64; default -> 80;};
            require(doc.get(key) instanceof String s && !s.isBlank() && s.length()<=limit,400,"INVALID_TASK_TEMPLATE_TEXT");
        }
        require(doc.get("output") instanceof String s && OUTPUT.contains(s),400,"INVALID_DELIVERY_TYPE");
        outputMimeType(doc);
        Object price=doc.get("priceWen");
        require((price instanceof Integer || price instanceof Long) && ((Number)price).longValue()>=0 && ((Number)price).longValue()<=9007199254740991L,400,"INVALID_FIXED_PRICE_WEN");
        return SkillCanonicalJson.write(doc);
    }
}
