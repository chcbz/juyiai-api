package cn.jia.wx.service.impl;

import cn.jia.wx.mapper.MpInfoMapper;
import cn.jia.wx.service.MiniProgramCodes;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;


/** WeChat transport and application credentials; deliberately unaware of tool semantics. */
@Service
final class MiniProgramCodesImpl implements MiniProgramCodes {
    private final MpInfoMapper accounts;
    private final HttpClient http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build();
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private record Token(String value,long expires) {}
    private final Map<String,Token> tokens=new HashMap<>();
    MiniProgramCodesImpl(MpInfoMapper accounts){this.accounts=accounts;}
    private HttpResponse<byte[]> post(String endpoint,Map<String,Object> body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("https://api.weixin.qq.com/"+endpoint)).timeout(Duration.ofSeconds(6)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofByteArray());if(result.statusCode()!=200)throw unavailable();return result;
    }
    private synchronized String accessToken(String appId) throws Exception {
        String secret=accounts.activeMiniProgramSecret(appId);
        if(secret==null || secret.isBlank()){tokens.remove(appId);throw new Unavailable("WECHAT_MINIPROGRAM_NOT_CONFIGURED");}
        var cached=tokens.get(appId);
        if(cached!=null && System.currentTimeMillis()<cached.expires())return cached.value();
        var body=JSON.readTree(post("cgi-bin/stable_token",Map.of("grant_type","client_credential","appid",appId,"secret",secret,"force_refresh",false)).body());
        var value=body.path("access_token").asText("");long seconds=body.path("expires_in").asLong(0);
        if(!value.matches("[A-Za-z0-9._~-]{8,1024}")||seconds<=60)throw unavailable();
        tokens.put(appId,new Token(value,System.currentTimeMillis()+(Math.min(seconds,7200)-60)*1000));return value;
    }
    @Override public Image generate(String appId,String page,String scene,boolean transparent){
        try {
            var bytes=post("wxa/getwxacodeunlimit?access_token="+accessToken(appId),Map.of("scene",scene,"page",page,"env_version","release","check_path",true,"width",transparent?340:280,"is_hyaline",transparent)).body();
            boolean png=bytes.length>=8 && Arrays.equals(bytes,0,8,new byte[]{(byte)137,80,78,71,13,10,26,10},0,8);
            boolean jpeg=bytes.length>=4 && (bytes[0]&255)==255 && (bytes[1]&255)==216 && (bytes[bytes.length-2]&255)==255 && (bytes[bytes.length-1]&255)==217;
            if(bytes.length>256*1024||(!png&&(transparent||!jpeg)))throw unavailable();
            return new Image(png?"image/png":"image/jpeg",bytes);
        }catch(Unavailable e){throw e;}catch(InterruptedException e){Thread.currentThread().interrupt();throw unavailable();}catch(Exception e){throw unavailable();}
    }
    private static Unavailable unavailable(){return new Unavailable("WECHAT_MINIPROGRAM_CODE_UNAVAILABLE");}
}
