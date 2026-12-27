package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.service.impl.team.core.TeamFailure;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static cn.jia.agent.service.impl.team.nativeexec.NativeAttempts.*;
import static cn.jia.agent.service.impl.team.nativeexec.NativeWire.*;

class TeamNativeManifestTest {
    @Test void exactBridgeManifestsAndNoSubstitution() throws Exception {
        var json=new ObjectMapper();
        var file=Path.of(System.getenv("CYF_GSS_RUNTIME_TEST_SOURCE"),"conf/codex-bridge/test/fixtures/team-node-1.json");
        var fixture=json.readTree(Files.readAllBytes(file)); int count=0;
        for (String template:List.of("notice","campaign")) for (var trace:fixture.path(template)) {
            var b=new Binding(); var j=new Journal();
            var ctx=trace.get(2).at("/response/body/data");
            b.digest=ctx.get("bindingDigest").asText();
            var refs=List.of(json.treeToValue(ctx.get("inputManifest"),Ref[].class));
            var ports=List.of(json.treeToValue(ctx.get("outputPorts"),String[].class));
            var v=new View(List.of(),refs,List.of(),ports,ctx.get("inputDigest").asText(),ctx.get("decisionDigest").asText());
            for (var call:trace) {
                var path=call.path("path").asText(); var result=call.at("/response/body/data");
                if (path.endsWith("/team/admission")) b.admission=result.get("admissionId").asText();
                if (call.has("multipart")) {
                    var form=call.get("multipart"); var f=form.get("file");
                    var u=new Upload(f.get("name").asText(),f.get("contentType").asText(),f.get("utf8").asText().getBytes(UTF_8),form.get("sha256").asText());
                    String id=result.get("outputId").asText();
                    assertEquals(json.convertValue(result,Map.class),stage(b,j,v,id,u));
                    assertThrows(TeamFailure.class,()->stage(b,j,v,id+"x",u));
                }
                if (path.contains("/result-commits/")) {
                    var row=new Row(null,"e","r","n","w",1,1,"STARTED",true,1,b,j);
                    var request=map(json.convertValue(call.at("/body/data"),Map.class));
                    String manifest=path.substring(path.lastIndexOf('/')+1);
                    assertEquals(ports,validate(row,v,manifest,request).outputs().stream().map(a->a.port()).toList());
                    assertEquals(ports.size(),validate(row,v,manifest,null).outputs().size());
                    request.put("inputReceipts",List.of());
                    assertThrows(TeamFailure.class,()->validate(row,v,manifest,request)); count++;
                }
            }
        }
        assertEquals(7,count);
    }
}
