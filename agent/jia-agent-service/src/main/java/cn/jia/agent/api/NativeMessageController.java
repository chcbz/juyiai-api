package cn.jia.agent.api;

import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.service.ToolResultActions;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/internal/agent/executions/messages")
public class NativeMessageController {
    private final AgentRuntimeAuthenticationService auth;
    private final MessageSendSkill skill;
    private final ToolResultActions results;
    public NativeMessageController(AgentRuntimeAuthenticationService auth,MessageSendSkill skill,ToolResultActions results){this.results=results;this.auth=auth;this.skill=skill;}
    public record Take(String installationId,String packageSha256,String operation) {}
    public record Finish(String operation,String claim,String status) {
        @Override public String toString(){return "Finish[redacted]";}
    }
    @PostMapping("/take") public ResponseEntity<?> take(Authentication principal,@RequestBody JsonRequest<Take> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");var d=request.data();
        // Filter authentication is mandatory even for probes. Re-discover under the
        // normal mutation fence on a hit; explicit operations are never probes.
        if(d.operation()==null && !results.hasPendingMessage(proof)) return RunningExecutionEndpoint.ok(java.util.List.of());
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->d.operation()==null
                ?results.takeMessage(proof,d.installationId(),d.packageSha256())
                :skill.take(proof,d.installationId(),d.packageSha256(),d.operation())));
    }
    @PostMapping("/finish") public ResponseEntity<?> finish(Authentication principal,@RequestBody JsonRequest<Finish> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");var d=request.data();
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->d.claim()!=null && d.claim().startsWith("r:")
                ?results.finishMessage(proof,d.operation(),d.claim(),d.status())
                :skill.finish(proof,d.operation(),d.claim(),d.status())));
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> reject(PositionSkillException e){
        return ResponseEntity.status(e.status()).header("Cache-Control","private, no-store").body(JsonResult.failure(e.getMessage(),e.getMessage()));
    }
}
