package cn.jia.agent.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import cn.jia.agent.position.PositionSkillException;

/** Server-side, fixed app/page, only after an owning private execution has authorized a published tool. */
@Service
final class QuickToolWeChatCode {
    private final String secret;
    private final HttpClient http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build();
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private String token=""; private long expires;
    QuickToolWeChatCode(@Value("${juyi.quick-tools.wx3dabdf50e487e770.secret:}") String secret){this.secret=secret;}
    private HttpResponse<byte[]> post(String endpoint,Map<String,Object> body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("https://api.weixin.qq.com/"+endpoint)).timeout(Duration.ofSeconds(6)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofByteArray());if(result.statusCode()!=200)throw unavailable();return result;
    }
    private synchronized String accessToken() throws Exception {
        if(secret.isBlank())throw new PositionSkillException(503,"WECHAT_MINIPROGRAM_NOT_CONFIGURED");
        if(System.currentTimeMillis()<expires)return token;
        var body=JSON.readTree(post("cgi-bin/stable_token",Map.of("grant_type","client_credential","appid","wx3dabdf50e487e770","secret",secret,"force_refresh",false)).body());
        var value=body.path("access_token").asText("");long seconds=body.path("expires_in").asLong(0);
        if(!value.matches("[A-Za-z0-9._~-]{8,1024}")||seconds<=60)throw unavailable();
        token=value;expires=System.currentTimeMillis()+(Math.min(seconds,7200)-60)*1000;return token;
    }
    Map<String,Object> image(String code){
        if(!code.matches("t_[A-Za-z0-9_-]{22}"))throw new PositionSkillException(400,"INVALID_TOOL_CODE");
        try {
            var bytes=post("wxa/getwxacodeunlimit?access_token="+accessToken(),Map.of("scene",code,"page","pages/index/index","env_version","release","check_path",true,"width",280)).body();
            boolean png=bytes.length>=8 && Arrays.equals(bytes,0,8,new byte[]{(byte)137,80,78,71,13,10,26,10},0,8);
            boolean jpeg=bytes.length>=4 && (bytes[0]&255)==255 && (bytes[1]&255)==216 && (bytes[bytes.length-2]&255)==255 && (bytes[bytes.length-1]&255)==217;
            if(bytes.length>256*1024||(!png&&!jpeg))throw unavailable();
            return Map.of("mime",png?"image/png":"image/jpeg","code",code,"base64",Base64.getEncoder().encodeToString(bytes));
        }catch(PositionSkillException e){throw e;}catch(InterruptedException e){Thread.currentThread().interrupt();throw unavailable();}catch(Exception e){throw unavailable();}
    }
    private static PositionSkillException unavailable(){return new PositionSkillException(503,"WECHAT_MINIPROGRAM_CODE_UNAVAILABLE");}
}
