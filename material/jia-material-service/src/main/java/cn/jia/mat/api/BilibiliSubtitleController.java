package cn.jia.mat.api;

import cn.jia.core.entity.JsonResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.*;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Anonymous, public tracks only. Neither a URL proxy nor an authenticated Bilibili client. */
@RestController
@RequestMapping("/media/bilibili-subtitles")
public final class BilibiliSubtitleController {
    private final Semaphore slots=new Semaphore(4);
    private static final JsonMapper JSON=JsonMapper.builder().build();
    static boolean track(URI u){return "https".equals(u.getScheme()) && Set.of("aisubtitle.hdslb.com","i0.hdslb.com","i1.hdslb.com","i2.hdslb.com").contains(Objects.toString(u.getHost(),"")) && u.getUserInfo()==null && u.getPort()==-1 && u.getRawPath()!=null && u.getRawPath().startsWith("/bfs/") && !u.getRawPath().contains("..") && u.getFragment()==null;}
    private static JsonNode read(URI uri) throws IOException {
        var c=(HttpURLConnection)uri.toURL().openConnection();c.setInstanceFollowRedirects(false);c.setConnectTimeout(4000);c.setReadTimeout(5000);c.setRequestProperty("User-Agent","JuyiAI subtitle reader");
        try {if(c.getResponseCode()!=200 || c.getContentLengthLong()>2097152)throw new IOException();
            try(var in=c.getInputStream()){byte[] bytes=in.readNBytes(2097153);if(bytes.length>2097152)throw new IOException();return JSON.readTree(bytes);}
        }finally{c.disconnect();}
    }
    private static ResponseEntity<?> fail(int status,String msg){return ResponseEntity.status(status).body(JsonResult.failure("SUBTITLE_UNAVAILABLE",msg));}
    @GetMapping public ResponseEntity<?> get(@RequestParam String bv,@RequestParam(defaultValue="1") int part){
        if(!bv.matches("BV[A-Za-z0-9]{10}")||part<1||part>10000)return fail(400,"视频编号或分 P 无效。");
        if(!slots.tryAcquire())return fail(429,"读取人数较多，请稍后再试。");
        try {
            var view=read(URI.create("https://api.bilibili.com/x/web-interface/view?bvid="+bv));if(view.path("code").asInt(-1)!=0)return fail(422,"视频不可公开读取。");
            long cid=view.path("data").path("pages").path(part-1).path("cid").asLong(0);if(cid<=0)return fail(422,"未找到该分 P。");
            var player=read(URI.create("https://api.bilibili.com/x/player/v2?bvid="+bv+"&cid="+cid));if(player.path("code").asInt(-1)!=0)return fail(422,"B站暂未开放此视频的字幕。");
            var tracks=player.path("data").path("subtitle").path("subtitles");URI chosen=null;
            for(var t:tracks){String url=t.path("subtitle_url").asText("");var u=URI.create(url.startsWith("//")?"https:"+url:url);if(!track(u))continue;if(chosen==null)chosen=u;if(t.path("lan").asText("").contains("zh")){chosen=u;break;}}
            if(chosen==null)return fail(422,"该分 P 没有可公开读取的字幕；如有 BCC 文件可直接导入。");
            var body=read(chosen).path("body");if(!body.isArray()||body.size()>30000)return fail(422,"无法读取字幕正文。");
            var lines=new ArrayList<Map<String,String>>();for(var cue:body){var t=cue.path("content");if(t.isTextual()&&!t.asText().isBlank())lines.add(Map.of("content",t.asText()));}
            if(lines.isEmpty())return fail(422,"字幕为空。");return ResponseEntity.ok(JsonResult.success(Map.of("body",lines)));
        }catch(Exception e){return fail(502,"暂时无法从B站读取字幕，请稍后重试或导入字幕文件。");}finally{slots.release();}
    }
}
