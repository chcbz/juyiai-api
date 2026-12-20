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
    record Page(java.util.List<QuickToolMapper.Item> items,String nextCursor,boolean hasMore) {}
    @GetMapping public ResponseEntity<?> catalog(@RequestParam org.springframework.util.MultiValueMap<String,String> query){
        if(!query.containsKey("pageSize") && !query.containsKey("cursor"))return RunningExecutionEndpoint.ok(tools.catalog());
        if(query.values().stream().anyMatch(v->v.size()!=1))return invalidPage();
        String size=query.getFirst("pageSize"),cursor=query.getFirst("cursor");
        if(size!=null && !size.matches("[1-9]|[1-4][0-9]|50"))return invalidPage();
        int limit=size==null?50:Integer.parseInt(size);
        long stamp=Long.MAX_VALUE;
        String after="";
        if(cursor!=null){
            if(!cursor.matches("[0-9]{1,19}:t_[A-Za-z0-9_-]{22}"))return invalidPage();
            int split=cursor.indexOf(':');
            try{stamp=Long.parseLong(cursor.substring(0,split));}catch(NumberFormatException e){return invalidPage();}
            after=cursor.substring(split+1);
        }
        var rows=tools.catalogPage(stamp,after,limit+1);
        boolean more=rows.size()>limit;
        String next=more?rows.get(limit-1).changedAt()+":"+rows.get(limit-1).code():null;
        var items=rows.stream().limit(limit).map(r->new QuickToolMapper.Item(r.code(),r.title())).toList();
        return RunningExecutionEndpoint.ok(new Page(items,next,more));
    }
    private static ResponseEntity<?> invalidPage(){
        return ResponseEntity.badRequest().header("Cache-Control","no-store").body(JsonResult.failure("INVALID_CATALOG_PAGE","请重新读取工具目录"));
    }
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
