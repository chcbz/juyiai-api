package cn.jia.agent.api;

import cn.jia.agent.messaging.VideoResultSkill;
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
@RequestMapping("/internal/agent/executions/videos")
public class NativeVideoController {
    private final AgentRuntimeAuthenticationService auth;
    private final ToolResultActions skill;
    public NativeVideoController(AgentRuntimeAuthenticationService auth,ToolResultActions skill){this.auth=auth;this.skill=skill;}
    @PostMapping("/bind") public ResponseEntity<?> bind(Authentication principal,@RequestBody JsonRequest<VideoResultSkill.Registration> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->skill.registerDevice(proof,request.data())));
    }
    @PostMapping("/jobs") public ResponseEntity<?> jobs(Authentication principal,@RequestBody JsonRequest<VideoResultSkill.Selection> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->skill.takeJob(proof,request.data())));
    }
    @PostMapping("/take") public ResponseEntity<?> take(Authentication principal,@RequestBody JsonRequest<VideoResultSkill.Selection> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->skill.takeVideo(proof,request.data())));
    }
    @PostMapping("/{verb:seal|public|reject}") public ResponseEntity<?> update(Authentication principal,@PathVariable("verb") String verb,@RequestBody JsonRequest<VideoResultSkill.Update> request){
        var proof=AgentRuntimeAuthenticationService.requireProof(principal);
        require(request!=null && request.data()!=null,400,"BAD_REQUEST");
        return RunningExecutionEndpoint.ok(auth.withNativeFence(principal,()->java.util.Map.of("phase",skill.updateVideo(proof,verb,request.data()))));
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> reject(PositionSkillException e){
        return ResponseEntity.status(e.status()).header("Cache-Control","private, no-store").body(JsonResult.failure(e.getMessage(),e.getMessage()));
    }
}
