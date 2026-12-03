package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.core.entity.JsonResult;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/agent/my-tools")
public final class MyQuickToolsController {
    private final QuickToolMapper tools;
    private final QuickToolWeChatCode codes;
    MyQuickToolsController(QuickToolMapper tools, QuickToolWeChatCode codes) { this.tools=tools; this.codes=codes; }

    private static QuickToolMapper.Owner owner(Authentication auth) {
        var s=AgentController.requireJwtScope(auth);
        return new QuickToolMapper.Owner(s.tenantId(),s.clientId(),s.ownerJiacn());
    }
    @GetMapping public ResponseEntity<?> list(Authentication auth,@RequestParam(defaultValue="") String after) {
        var rows=tools.summaries(owner(auth),after);
        var page=rows.subList(0,Math.min(rows.size(),50));
        return RunningExecutionEndpoint.ok(Map.of("items",page,"next",rows.size()>50?page.getLast().code():""));
    }
    @GetMapping("/{code}/wxacode") public ResponseEntity<?> qr(Authentication auth,@PathVariable String code) {
        var tool=tools.owned(owner(auth),code);
        PositionSkillException.require(tool!=null && tool.published(),404,"PUBLISHED_TOOL_REQUIRED");
        return RunningExecutionEndpoint.ok(codes.image(tool.code()));
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> problem(PositionSkillException e) {
        return ResponseEntity.status(e.status()).header("Cache-Control","private, no-store").body(JsonResult.failure(e.getMessage(),e.getMessage()));
    }
}
