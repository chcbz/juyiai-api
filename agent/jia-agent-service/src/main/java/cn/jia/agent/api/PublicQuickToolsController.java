package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.core.entity.JsonResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/agent/public-tools")
public final class PublicQuickToolsController {
    private final QuickToolMapper tools;
    private static final JsonMapper JSON=JsonMapper.builder().build();
    PublicQuickToolsController(QuickToolMapper tools){this.tools=tools;}
    @GetMapping public ResponseEntity<?> catalog(){return RunningExecutionEndpoint.ok(tools.catalog());}
    @GetMapping("/{code}") public ResponseEntity<?> read(@PathVariable String code){
        var text=code.matches("t_[A-Za-z0-9_-]{22}")?tools.published(code):null;
        if(text==null)return ResponseEntity.status(404).header("Cache-Control","no-store").body(JsonResult.failure("TOOL_NOT_FOUND","工具不存在或已下架"));
        var document=JSON.readValue(text,java.util.LinkedHashMap.class);
        document.remove("execution"); // The client never chooses the server executor or receives program source.
        var snapshot=document.remove("publication");
        if(snapshot!=null)document.put("publicationSha",cn.jia.agent.position.PositionSkillService.hash(cn.jia.agent.service.SkillCanonicalJson.write(snapshot)));
        return RunningExecutionEndpoint.ok(document);
    }
}
