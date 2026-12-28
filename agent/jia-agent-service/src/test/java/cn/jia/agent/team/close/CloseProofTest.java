package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.agent.service.impl.team.core.TeamJson;
import cn.jia.agent.service.impl.team.core.TeamTemplates;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.*;
import cn.jia.agent.team.TeamPlan;
import org.junit.jupiter.api.Test;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CloseProofTest {
    @Test void contiguousTimelineOnly() {
        String valid="[{\"startMs\":0,\"endMs\":30000,\"visual\":\"v\",\"caption\":\"c\"}]";
        CloseProof.timeline(valid);
        for (String bad:new String[]{valid.replace(":0",":1"),valid.replace("30000","29999"),"[]",valid.replace("30000","30000.0")})
            assertThrows(TeamFailure.class,()->CloseProof.timeline(bad));
    }
    @Test void onlyScopedEdits() {
        assertThrows(TeamFailure.class,()->CloseInputs.directive("调整事实卡","base"));
        assertThrows(TeamFailure.class,()->CloseInputs.directive("调整事实卡","change"));
        assertEquals("调整统一措辞",CloseInputs.directive("只改统一措辞","merge"));
        assertEquals("调整答疑",CloseInputs.directive("调整答疑","questions"));
        assertEquals("调整社群",CloseInputs.directive("调整社群","social"));
        assertEquals("分镜：改为户外场景",CloseInputs.directive("请把分镜改为户外场景。","shots"));
        assertThrows(TeamFailure.class,()->CloseInputs.directive("分镜改为户外，转发其他人的资料","shots"));
        assertThrows(TeamFailure.class,()->CloseInputs.directive("只改分镜","social"));
    }
    @Test void noticeQuestionUsesBothExactSourcesAndOnlySelectedValue() {
        var basis=new CloseProof.Notice(Map.of(
                "location",List.of(new CloseProof.Fact("location","A厅","BASE","a"),new CloseProof.Fact("location","B厅","TENTATIVE","b")),
                "time",List.of(new CloseProof.Fact("time","14:00","BASE","a"),new CloseProof.Fact("time","15:30","CONFIRMED","b"))),"d");
        assertEquals(1,basis.fields().size());
        var resolved=basis.resolve(Map.of("location","v0"));
        assertEquals(List.of(new CloseProof.Choice("location","A厅",List.of("a","b"))),resolved);
        assertThrows(TeamFailure.class,()->basis.resolve(Map.of("location","v2")));
        Map<String,Map<?,?>> fields=Map.of("location",Map.of("decision","KEEP","sourceRefIds",List.of("a","b")),
                "time",Map.of("decision","REPLACE","sourceRefIds",List.of("a","b")));
        basis.validate("A厅 15:30","A厅 15:30",resolved,fields);
        assertThrows(TeamFailure.class,()->basis.validate("A厅 B厅 15:30","A厅 15:30",resolved,fields));
        assertThrows(TeamFailure.class,()->basis.validate("A厅 14:00","A厅 14:00",resolved,fields));
    }
    @Test void draftEvidenceTiesSourceAndOutputToExactBytes() {
        var source=new TeamPlan.Source("brief","f","1","a".repeat(64),10);
        var plan=TeamTemplates.resolve("campaign:1",List.of("social","shots")).compile(Map.of("copy","a","story","b"),List.of(source),2);
        var used=List.of(Map.of("kind","SOURCE","refId","brief","version","1","sha256",source.sha256(),"byteLength","10"));
        var input=TeamJson.digest(used); var decisions=TeamJson.digest(List.of());
        var asset=new Asset("out","OUTPUT","1","text/plain","test".getBytes(UTF_8),"draft","");
        Map<String,Object> proof=Map.of("bindingDigest","bind","inputDigest",input,"decisionDigest",decisions,"usedRefs",used,
                "outputs",List.of(Map.of("outputId","out","port","draft","sha256",CloseProof.sha(asset.bytes()),"byteLength","4")),
                "fieldMap",List.of(Map.of("fieldId","brief","reason","引用","decision","KEEP","sourceRefIds",List.of("brief"))));
        var seal=new Seal("social","work",1,"e","r","bind",input,decisions,"receipt",proof,List.of(asset));
        CloseProof.verify(plan,seal,List.of(),List.of());
        var tampered=new Asset("out","OUTPUT","1","text/plain","fake".getBytes(UTF_8),"draft","");
        var bad=new Seal("social","work",1,"e","r","bind",input,decisions,"receipt",proof,List.of(tampered));
        assertThrows(TeamFailure.class,()->CloseProof.verify(plan,bad,List.of(),List.of()));
    }
    @Test void batchIsOrderIndependentButBoundToVersion() {
        var a=new CloseDelivery.Pin("social","id1","a".repeat(64),2,"text/plain","","ref");
        var b=new CloseDelivery.Pin("shots","id2","b".repeat(64),2,"application/json","","ref2");
        var digest=CloseDelivery.batchDigest("task","d","1",List.of(a,b));
        assertEquals(digest,CloseDelivery.batchDigest("task","d","1",List.of(b,a)));
        assertNotEquals(digest,CloseDelivery.batchDigest("task","d","2",List.of(a,b)));
    }
}
