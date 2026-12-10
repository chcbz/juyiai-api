package cn.jia.agent.api;

import cn.jia.agent.position.PositionSkillException;
import cn.jia.wx.service.MiniProgramCodes;
import org.springframework.stereotype.Service;
import java.util.Base64;
import java.util.Map;

@Service
final class QuickToolWeChatCode {
    private final MiniProgramCodes codes;
    QuickToolWeChatCode(MiniProgramCodes codes){this.codes=codes;}
    Map<String,Object> image(String code){return image(code,false);}
    Map<String,Object> image(String code,boolean transparent){
        if(!code.matches("t_[A-Za-z0-9_-]{22}"))throw new PositionSkillException(400,"INVALID_TOOL_CODE");
        try {
            var image=codes.generate("wx3dabdf50e487e770","pages/index/index",code,transparent);
            return Map.of("code",code,"mime",image.mime(),"base64",Base64.getEncoder().encodeToString(image.bytes()));
        } catch(MiniProgramCodes.Unavailable e){throw new PositionSkillException(503,e.getMessage());}
    }
}
