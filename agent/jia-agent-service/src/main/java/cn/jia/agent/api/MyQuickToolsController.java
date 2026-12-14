package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.core.entity.JsonResult;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/agent/my-tools")
public final class MyQuickToolsController {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final QuickToolMapper tools;
    private final QuickToolWeChatCode codes;
    private final QuickToolLifecycle lifecycle;
    MyQuickToolsController(QuickToolMapper tools, QuickToolWeChatCode codes, QuickToolLifecycle lifecycle) { this.tools=tools; this.codes=codes; this.lifecycle=lifecycle; }

    private static QuickToolMapper.Owner owner(Authentication auth) {
        var s=AgentController.requireJwtScope(auth);
        return new QuickToolMapper.Owner(s.tenantId(),s.clientId(),s.ownerJiacn());
    }
    record Idea(String title,String description,Map<String,Object> template) {}
    @PostMapping("/ideas") public ResponseEntity<?> createIdea(Authentication auth,
            @RequestHeader("Idempotency-Key") String key,@RequestBody cn.jia.core.entity.JsonRequest<Idea> body){
        var scope=owner(auth);var idea=body==null?null:body.data();
        PositionSkillException.require(idea!=null && idea.title()!=null,400,"INVALID_TOOL_INPUT");
        return RunningExecutionEndpoint.ok(lifecycle.createIdea(scope,key,idea.title().strip(),
                idea.description()==null?"":idea.description().strip(),idea.template()));
    }
    @GetMapping public ResponseEntity<?> list(Authentication auth,@RequestParam(defaultValue="") String after) {
        var rows=tools.summaries(owner(auth),after);
        var page=rows.subList(0,Math.min(rows.size(),50));
        return RunningExecutionEndpoint.ok(Map.of("items",page,"next",rows.size()>50?page.getLast().code():""));
    }
    @GetMapping("/{code}/draft") public ResponseEntity<?> draft(Authentication auth,@PathVariable String code){
        var row=tools.authorDraft(owner(auth),code); PositionSkillException.require(row!=null,404,"TOOL_NOT_FOUND");
        return RunningExecutionEndpoint.ok(Map.of("revision",row.revision(),"draftSha",PublishedToolOrders.draftSha(code,row.revision(),row.document()),"published",row.published(),"listed",row.listed(),"changed",row.changed(),"document",JSON.readValue(row.document(),Map.class)));
    }
    record DraftEdit(Long revision, Map<String,Object> document) {}
    @PostMapping("/{code}/draft") public ResponseEntity<?> editDraft(Authentication auth,@PathVariable String code,@RequestBody cn.jia.core.entity.JsonRequest<DraftEdit> body){
        var scope=owner(auth);var data=body==null?null:body.data();
        PositionSkillException.require(data!=null && data.revision()!=null && data.revision()>0,400,"INVALID_TOOL_INPUT");
        var updated=lifecycle.editDraft(scope,code,data.revision(),data.document());
        return RunningExecutionEndpoint.ok(Map.of("revision",updated.revision(),"changed",updated.changed()));
    }
    record Basics(Long revision,String title,String description) {}
    @PostMapping("/{code}/basics") public ResponseEntity<?> editBasics(Authentication auth,@PathVariable String code,@RequestBody cn.jia.core.entity.JsonRequest<Basics> body){
        var scope=owner(auth);var data=body==null?null:body.data();
        PositionSkillException.require(data!=null && data.revision()!=null && data.revision()>0 && data.title()!=null && data.description()!=null,400,"INVALID_TOOL_INPUT");
        var updated=lifecycle.editBasics(scope,code,data.revision(),data.title().strip(),data.description().strip());
        return RunningExecutionEndpoint.ok(Map.of("revision",updated.revision(),"changed",updated.changed()));
    }
    record Change(Long revision,Boolean listed) {}
    @PostMapping("/{code}/{action:publish|withdraw}") public ResponseEntity<?> change(Authentication auth,@PathVariable String code,@PathVariable String action,@RequestBody cn.jia.core.entity.JsonRequest<Change> body){
        var scope=owner(auth);var d=body==null?null:body.data();boolean publish="publish".equals(action);
        PositionSkillException.require(d!=null && d.revision()!=null && d.revision()>0 && publish==(d.listed()!=null),400,"INVALID_TOOL_INPUT");
        int count=publish?lifecycle.publish(scope,code,d.revision(),d.listed()):lifecycle.withdraw(scope,code,d.revision());
        PositionSkillException.require(count==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return RunningExecutionEndpoint.ok(Map.of("revision",d.revision()+1,"published",publish,"listed",publish && d.listed()));
    }
    @PostMapping("/{code}/delete") public ResponseEntity<?> delete(Authentication auth,@PathVariable String code,@RequestBody cn.jia.core.entity.JsonRequest<Change> body){
        var scope=owner(auth);var d=body==null?null:body.data();
        PositionSkillException.require(d!=null && d.revision()!=null && d.revision()>0 && d.listed()==null,400,"INVALID_TOOL_INPUT");
        PositionSkillException.require(tools.deleteUnpublished(scope,code,d.revision())==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return RunningExecutionEndpoint.ok(Map.of("deleted",true));
    }
    @GetMapping("/{code}/wxacode") public ResponseEntity<?> qr(Authentication auth,@PathVariable String code,@RequestParam(name="transparent",defaultValue="false") boolean transparent) {
        var tool=tools.owned(owner(auth),code);
        PositionSkillException.require(tool!=null && tool.published(),404,"PUBLISHED_TOOL_REQUIRED");
        return RunningExecutionEndpoint.ok(codes.image(tool.code(),transparent));
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> problem(PositionSkillException e) {
        return ResponseEntity.status(e.status()).header("Cache-Control","private, no-store").body(JsonResult.failure(e.getMessage(),e.getMessage()));
    }
}
