package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.security.*;
import cn.jia.agent.service.*;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.RuntimeScope;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ExecutionQuickToolsTest {
    @Test void publicCatalogPagesUseLastVisibleRowAndKeepLegacyArray() throws Exception {
        var tools=mock(QuickToolMapper.class);
        var mvc=MockMvcBuilders.standaloneSetup(new PublicQuickToolsController(tools)).build();
        String a="t_"+"a".repeat(22),b="t_"+"b".repeat(22),path="/agent/public-tools";
        when(tools.catalogPage(Long.MAX_VALUE,"",2)).thenReturn(List.of(
            new QuickToolMapper.CatalogRow(a,"one",123),new QuickToolMapper.CatalogRow(b,"two",123)));
        when(tools.catalogPage(123,a,2)).thenReturn(List.of(new QuickToolMapper.CatalogRow(b,"two",123)));
        var get=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        assertTrue(json.readTree(mvc.perform(get).andReturn().getResponse().getContentAsByteArray()).path("data").isArray());
        var first=json.readTree(mvc.perform(get.param("pageSize","1")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
        assertEquals("123:"+a,first.path("nextCursor").asText());assertEquals(1,first.path("items").size());
        var last=json.readTree(mvc.perform(get.param("cursor","123:"+a)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
        assertFalse(last.path("hasMore").asBoolean());assertEquals(b,last.path("items").get(0).path("code").asText());
        mvc.perform(get.param("cursor","bad")).andExpect(status().isBadRequest());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).param("pageSize","51")).andExpect(status().isBadRequest());
    }
    @Test void toolHistoryUsesAuthenticatedPayerAndOnlyAcceptsOneCursor() throws Exception {
        var orders=mock(PublishedToolOrders.class);
        var mvc=MockMvcBuilders.standaloneSetup(new PublishedToolOrdersController(orders)).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none")
                .subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","owner").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        var actor=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","owner");
        var cursor="atco2_"+"a".repeat(32);
        var item=new ToolOrderHistory.Item("t_"+"a".repeat(22),"42","b".repeat(64),"工具","RUNNING",123L,false);
        when(orders.history(actor,cursor)).thenReturn(new ToolOrderHistory.Page(List.of(item),456L,null));
        String path="/agent/tool-orders";
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)).andExpect(status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).principal(auth).param("payer","other"))
                .andExpect(status().isBadRequest());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).principal(auth).param("before",cursor,cursor))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(orders);
        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).principal(auth).param("before",cursor))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("private, no-store",response.getHeader("Cache-Control"));
        var envelope=tools.jackson.databind.json.JsonMapper.builder().build().readValue(response.getContentAsByteArray(),Map.class);
        assertEquals("E0",envelope.get("code"));
        var data=(Map<?,?>)envelope.get("data");
        assertEquals(Set.of("items","serverTime","nextCursor"),data.keySet());assertNull(data.get("nextCursor"));
        var entry=(Map<?,?>)((List<?>)data.get("items")).getFirst();
        assertEquals(Set.of("code","taskId","publicationSha","title","phase","createdAt","readOnly"),entry.keySet());
        assertEquals(false,entry.get("readOnly"));
        assertEquals("42",entry.get("taskId"));
        assertTrue(((Map<?,?>)QuickToolContract.describe(true).get("task")).get("watch").toString().contains("canLeave"));
    }

    @Test void manualIdeaIsPrivateIdempotentAndNeverExecutableUntilCompleted() throws Exception {
        var repo=mock(QuickToolMapper.class);
        var lifecycle=new QuickToolLifecycle(repo,mock(QuickToolPublicationCheck.class),true);
        var mvc=MockMvcBuilders.standaloneSetup(new MyQuickToolsController(repo,mock(QuickToolWeChatCode.class),lifecycle)).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none")
                .claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        var owner=new QuickToolMapper.Owner("t","c","me");
        var receipts=new HashMap<String,QuickToolMapper.IdeaRequest>();
        doAnswer(call->{receipts.putIfAbsent(call.getArgument(0),new QuickToolMapper.IdeaRequest(call.getArgument(1),call.getArgument(2)));return null;})
                .when(repo).reserveIdea(anyString(),anyString(),anyString());
        when(repo.ideaRequest(anyString())).thenAnswer(call->receipts.get((String)call.getArgument(0)));
        var doc=SkillCanonicalJson.write(Map.of("operation","idea","title","分账","description",""));
        when(repo.create(eq(owner),anyString(),eq(doc),anyLong())).thenReturn(1);
        var key="e2483ca7-434d-4ecf-9989-276d22c3ad1b";
        var create=post("/agent/my-tools/ideas").principal(auth).header("Idempotency-Key",key).contentType("application/json").content("""
                {"protocolVersion":1,"requestId":"idea","data":{"title":" 分账 "}}
                """);
        mvc.perform(create).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.operation").value("idea"));
        var code=receipts.values().iterator().next().code();
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,1,doc,false,false));
        mvc.perform(create).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.code").value(code));
        verify(repo,times(1)).create(eq(owner),eq(code),eq(doc),anyLong());
        assertThrows(PositionSkillException.class,()->lifecycle.createIdea(owner,key,"不同","",null));
        assertThrows(PositionSkillException.class,()->lifecycle.createIdea(owner,key," ","",null));
        assertThrows(PositionSkillException.class,()->lifecycle.publish(owner,code,1,true));
        assertThrows(PositionSkillException.class,()->lifecycle.editBasics(owner,code,2,"新名称",""));
        when(repo.editBasics(eq(owner),eq(code),eq(1L),eq("新名称"),eq(""),anyLong())).thenReturn(1);
        lifecycle.editBasics(owner,code,1,"新名称","");
        var complete=Map.<String,Object>of("operation","code","title","分账","description","按人数分摊","files",Map.of("index.html","<p>ok</p>","style.css","","main.js",""));
        when(repo.edit(eq(owner),eq(code),eq(1L),anyString(),anyLong())).thenReturn(1);
        lifecycle.editDraft(owner,code,1,complete);
        verify(repo,never()).publish(any(),anyString(),anyLong(),anyBoolean(),anyLong());
        when(repo.owned(owner,code)).thenReturn(null);
        mvc.perform(create).andExpect(status().isConflict());
        when(repo.create(any(),anyString(),eq(doc),anyLong())).thenReturn(1);
        assertNotEquals(code,lifecycle.createIdea(new QuickToolMapper.Owner("t","c","other"),key,"分账","",null).code());
    }
    @Test void seedTemplateHasNoExecutorAndCannotBeSubmittedAsACompleteTool(){
        var seed=Map.<String,Object>of("operation","task","title","工具","description","用途","delivery","结果","inputLabel","输入",
                "output","image","priceWen",0,"files",Map.of("index.html","<p>ok</p>","style.css","","main.js",""));
        QuickToolContract.taskDraft(seed,true);
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(seed));
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(Map.of("operation","idea","template",seed)));
    }
    @Test void runtimeActivityOnlyAdmitsExactAuthenticatedPostLane(){
        String path="/internal/agent/executions/exec/runs/run/activity";
        var req=new org.springframework.mock.web.MockHttpServletRequest("POST",path);
        assertTrue(AgentRuntimeAuthenticationFilter.selectsRuntimeCredentialLane(req));assertTrue(AgentRuntimeAuthenticationFilter.allowed(req));
        req.setQueryString("extra=1");assertFalse(AgentRuntimeAuthenticationFilter.allowed(req));
        assertFalse(AgentRuntimeAuthenticationFilter.allowed(new org.springframework.mock.web.MockHttpServletRequest("GET",path)));
    }
    @Test void externalWaitCannotOverrideTerminalOrProduceAReceipt(){
        assertEquals("QUEUED",ToolOrderActivityController.phase(null,null,null,false,null));
        assertEquals("RUNNING",ToolOrderActivityController.phase(null,null,"c",false,"ADMITTED"));
        assertEquals("WAITING_PROVIDER",ToolOrderActivityController.phase("pending","RUNNING","c",true,"ADMITTED"));
        assertEquals("FAILED",ToolOrderActivityController.phase(null,null,null,false,"DEAD"));
        assertEquals("RESULT_READY",ToolOrderActivityController.phase(null,"RESULT_COMMITTED","c",true,"ADMITTED"));
        assertEquals("ACCEPTING",ToolOrderActivityController.phase("pending","RESULT_COMMITTED","c",true,"ADMITTED"));
        assertEquals("ACCEPTED",ToolOrderActivityController.phase("accepted","RESULT_COMMITTED","c",true,"ADMITTED"));
    }
    @Test void confirmedMaterialSdkIsOnlyAdvertisedForTaskTools(){
        for(boolean enabled:List.of(false,true)){
            var bundle=(Map<?,?>)QuickToolContract.describe(enabled).get("codeBundle");
            var capabilities=(List<?>)bundle.get("taskCapabilities");
            assertFalse(capabilities.contains("schedules.create"));
            assertFalse(capabilities.contains("schedules.watch"));
            var task=(Map<?,?>)QuickToolContract.describe(enabled).get("task");
            assertTrue(task.get("schedule").toString().contains("inputLabel"));
            assertFalse(task.get("schedule").toString().contains("juyi.schedules"));
            for(String method:List.of("tasks.newRound","materials.pick","materials.watch","materials.readThumbnail"))assertEquals(enabled,capabilities.contains(method));
            assertEquals(List.of(),bundle.get("capabilities"));
        }
    }
    @Test void directOrderRequiresExactGrantAndOnlyAcceptsRawText(){
        var doc=new HashMap<String,Object>(Map.of("operation","task","title","例","description","说明","agentId","a","skillKey","s","delivery","结果","inputLabel","输入","priceWen",1,"output","image","files",Map.of("index.html","<p>test</p>","main.js","","style.css","")));
        var config=new HashMap<String,Object>(Map.of("mode","capability","operation","images.generate","arguments",Map.of("prompt","$input.text")));
        doc.put("execution",config);
        assertTrue(QuickToolContract.document(doc).contains("images.generate"));
        var spec=QuickToolContract.fixedExecution(doc);
        assertEquals(Map.of("mode","capability","operation","images.generate"),spec);
        var life=new QuickToolLifecycle(null,null,true);var hash="a".repeat(64);
        assertThrows(PositionSkillException.class,()->life.requireDirect(spec,hash,"image/png"));
        life.setDirectGrants("images.generate:"+hash+":image/png");
        life.requireDirect(spec,hash,"image/png");
        assertEquals(Map.of("images.generate","image/png"),life.directOperations());
        assertThrows(PositionSkillException.class,()->life.requireDirect(spec,"b".repeat(64),"image/png"));
        assertThrows(PositionSkillException.class,()->life.requireDirect(spec,hash,"application/pdf"));
        config.put("arguments",Map.of("prompt","$input.text","file","$input.file"));
        var fileSpec=QuickToolContract.fixedExecution(doc);
        assertEquals("file",fileSpec.get("input"));
        assertThrows(PositionSkillException.class,()->life.requireDirect(fileSpec,hash,"image/png"));
        life.setDirectGrants("images.generate:"+hash+":image/png:file");
        assertEquals(List.of("images.generate"),life.directFileOperations());
        life.requireDirect(fileSpec,hash,"image/png");
        assertThrows(PositionSkillException.class,()->life.requireDirect(spec,hash,"image/png"));
        config.put("arguments",Map.of("prompt","$input.text","file","https://example.org"));
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
        config.put("arguments",Map.of("prompt","$input.text"));
        config.put("url","https://example.org");assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));config.remove("url");
        config.put("arguments",Map.of("prompt","$input.secret"));assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
    }
    @Test void programIsClosedAndIndependentOfBrowserFiles(){
        var doc=new HashMap<String,Object>(Map.of("operation","task","title","例","description","说明","agentId","a","skillKey","s","delivery","结果","inputLabel","输入","priceWen",1,"output","file","files",Map.of("index.html","<p>test</p>","main.js","","style.css","")));
        assertNull(QuickToolContract.program(doc));
        doc.put("execution",Map.of("mode","agent"));assertNull(QuickToolContract.program(doc));
        var config=new HashMap<>(Map.of("mode","program","language","python","entry","main.py","source","print('demo')"));
        doc.put("execution",config);assertTrue(QuickToolContract.document(doc).contains("main.py"));
        config.put("network","true");assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));config.remove("network");
        config.put("entry","../main.py");assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
        config.put("language","node");config.put("entry","main.mjs");assertEquals(config,QuickToolContract.program(doc));
        config.put("source","界".repeat(11000));assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
    }
    @Test void dualModeRequiresExplicitFreeTextAgentTermsWithoutResultActions(){
        var d=new HashMap<String,Object>(Map.of("operation","task","title","读书计划","description","说明","agentId","a","skillKey","s","delivery","结果","inputLabel","输入","priceWen",0,"output","file","files",Map.of("index.html","<p>test</p>","main.js","","style.css","")));
        d.put("acceptanceMode","auto");d.put("outputMimeType","text/plain");
        assertFalse(QuickToolContract.document(d).contains("executionModes"));
        d.put("executionModes",List.of("immediate","scheduled"));
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(d));
        d.put("schedulePersona","reader");
        assertTrue(QuickToolContract.document(d).contains("executionModes"));
        for(var bad:List.of(Map.of("executionModes",List.of("scheduled","unknown")),Map.of("resultSkill","message-send"),
                Map.of("priceWen",1),Map.of("acceptanceMode","manual"),Map.of("outputMimeType","application/pdf"),
                Map.of("execution",Map.of("mode","capability","operation","test","arguments",Map.of("prompt","$input.text"))))) {
            var changed=new HashMap<>(d);changed.putAll(bad);
            assertThrows(PositionSkillException.class,()->QuickToolContract.document(changed));
        }
    }
    @Test void scheduleIsAnOptionalArmoryTaskCapability(){
        var d=new HashMap<String,Object>(Map.of("operation","task","title","例","description","说明","agentId","a","skillKey","s","delivery","结果","inputLabel","输入","priceWen",0,"output","file","files",Map.of("index.html","<p>test</p>","main.js","","style.css","")));
        d.put("schedulePersona","role");d.put("outputMimeType","text/plain");
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(d));
        d.put("acceptanceMode","auto");assertTrue(QuickToolContract.document(d).contains("schedulePersona"));
        d.put("priceWen",1);assertThrows(PositionSkillException.class,()->QuickToolContract.document(d));
    }
    @Test void orderMaterialsRequireCanonicalVersionedReferencesOnly(){
        var item=Map.of("fileId","f1","version","3");
        var refs=PublishedToolOrdersController.attachments(Map.of("attachments",List.of(item)));
        assertEquals(List.of(new AgentTaskCreationOperationService.InputReference("f1",3,"INPUT")),refs);
        assertTrue(PublishedToolOrdersController.attachments(Map.of()).isEmpty());
        for(var invalid:List.of(List.of(item,item),List.of(Map.of("fileId","f1","version","03")),List.of(Map.of("fileId","f1","version","2147483648")),List.of(Map.of("fileId","f1","version","1","owner","other"))))
            assertThrows(PositionSkillException.class,()->PublishedToolOrdersController.attachments(Map.of("attachments",invalid)));
    }
    @Test void authorCodeBundleRequiresThreeLocalFilesAndRetainsSource() {
        var sources=new HashMap<String,Object>(Map.of("index.html","<output>你好</output>","style.css","","main.js","console.log(42)"));
        var doc=Map.of("title","测试","description","测试","operation","code","files",sources);
        assertTrue(QuickToolContract.document(doc).contains("console.log(42)"));
        sources.put("extra.js","");assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
        sources.remove("extra.js");sources.put("main.js","大".repeat(12000));assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
        sources.remove("main.js");assertThrows(PositionSkillException.class,()->QuickToolContract.document(doc));
    }
    @Test void publishedCodeKeepsSourceAndRejectsInvalidDraftAtPublication() throws Exception {
        var repo=mock(QuickToolMapper.class); var checks=mock(QuickToolPublicationCheck.class);
        var lifecycle=new QuickToolLifecycle(repo,checks,false); var owner=new QuickToolMapper.Owner("t","c","me");var code="t_"+"z".repeat(22);
        var files=Map.of("index.html","<button>运行</button>","style.css","button{color:red}","main.js","document.title='已运行'");
        var encoded=QuickToolContract.document(Map.of("title","demo","description","demo","operation","code","files",files));
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,1,encoded,false,false));
        lifecycle.publish(owner,code,1,false);verify(repo).publish(eq(owner),eq(code),eq(1L),eq(false),anyLong());verifyNoInteractions(checks);
        when(repo.published(code)).thenReturn(encoded);MockMvcBuilders.standaloneSetup(new PublicQuickToolsController(repo)).build()
            .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/public-tools/"+code)).andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.files['main.js']").value(files.get("main.js")));
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,2,"{\"operation\":\"code\"}",true,false));
        assertThrows(PositionSkillException.class,()->lifecycle.publish(owner,code,2,false));verify(repo,never()).publish(eq(owner),eq(code),eq(2L),anyBoolean(),anyLong());
    }
    @Test void armoryScopesListAndQrToJwtOwnerAndPublishedTool() throws Exception {
        String code="t_"+"x".repeat(22);
        var repo=mock(QuickToolMapper.class);
        var wx=mock(cn.jia.wx.service.MiniProgramCodes.class);
        var mvc=MockMvcBuilders.standaloneSetup(new MyQuickToolsController(repo,new QuickToolWeChatCode(wx),mock(QuickToolLifecycle.class))).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none")
                .claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        var owner=new QuickToolMapper.Owner("t","c","me");
        var qr=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/my-tools/"+code+"/wxacode").principal(auth);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/my-tools").principal(auth).param("owner","other")).andExpect(status().isOk());
        verify(repo).summaries(owner,"");
        var shareQr=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/my-tools/"+code+"/wxacode").param("transparent","true").principal(auth);
        mvc.perform(qr).andExpect(status().isNotFound());
        mvc.perform(shareQr).andExpect(status().isNotFound());
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,1,"{}",false,false));
        mvc.perform(qr).andExpect(status().isNotFound());
        mvc.perform(shareQr).andExpect(status().isNotFound()); verifyNoInteractions(wx);
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,2,"{}",true,false));
        when(wx.generate("wx3dabdf50e487e770","pages/index/index",code,false)).thenReturn(new cn.jia.wx.service.MiniProgramCodes.Image("image/png",new byte[]{1}));
        mvc.perform(qr).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.code").value(code));
        when(wx.generate("wx3dabdf50e487e770","pages/index/index",code,true)).thenReturn(new cn.jia.wx.service.MiniProgramCodes.Image("image/png",new byte[]{2}));
        mvc.perform(shareQr).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.base64").value("Ag=="));
        verify(wx).generate("wx3dabdf50e487e770","pages/index/index",code,false);
        verify(wx).generate("wx3dabdf50e487e770","pages/index/index",code,true);
    }
    @Test void armoryPreviewsDraftAndMutatesOnlyItsReviewedRevision() throws Exception {
        var repo=mock(QuickToolMapper.class); var checks=mock(QuickToolPublicationCheck.class);
        var lifecycle=new QuickToolLifecycle(repo,checks,false);
        var mvc=MockMvcBuilders.standaloneSetup(new MyQuickToolsController(repo,mock(QuickToolWeChatCode.class),lifecycle)).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none")
                .claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        var who=new QuickToolMapper.Owner("t","c","me");var code="t_"+"x".repeat(22);var base="/agent/my-tools/"+code;
        var preview=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base+"/draft").principal(auth);
        mvc.perform(preview).andExpect(status().isNotFound());
        var draft=SkillCanonicalJson.write(Map.of("title","sample","description","example","operation","code","files",Map.of("index.html","<p>ok</p>","style.css","","main.js","")));
        when(repo.owned(who,code)).thenReturn(new QuickToolMapper.Draft(code,2,draft,false,false));
        when(repo.authorDraft(who,code)).thenReturn(new QuickToolMapper.AuthorDraft(2,draft,false,false,false));
        mvc.perform(preview).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.changed").value(false)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.document.title").value("sample"));
        var fullDraft=post(base+"/draft").principal(auth).contentType("application/json").content("""
                {"protocolVersion":1,"requestId":"edit","data":{"revision":2,"document":{"title":"split","description":"per person","operation":"code","files":{"index.html":"<p>sum</p>","style.css":"","main.js":""}}}}
                """);
        mvc.perform(fullDraft).andExpect(status().isConflict());
        when(repo.edit(eq(who),eq(code),eq(2L),anyString(),anyLong())).thenReturn(1);
        mvc.perform(fullDraft).andExpect(status().isOk());
        mvc.perform(post(base+"/draft").principal(auth).contentType("application/json").content("""
                {"protocolVersion":1,"requestId":"bad","data":{"revision":2,"document":{"title":"x","description":"y","operation":"none","publication":{}}}}
                """)).andExpect(status().isBadRequest());
        var publish=post(base+"/publish").principal(auth).contentType("application/json").content("{\"protocolVersion\":1,\"requestId\":\"p\",\"data\":{\"revision\":2,\"listed\":false}}");
        when(repo.publish(eq(who),eq(code),eq(2L),eq(false),anyLong())).thenReturn(1);
        mvc.perform(publish).andExpect(status().isOk());
        when(repo.owned(who,code)).thenReturn(new QuickToolMapper.Draft(code,3,draft,true,false));
        mvc.perform(publish).andExpect(status().isConflict());
        when(repo.withdraw(eq(who),eq(code),eq(3L),anyLong())).thenReturn(1);
        mvc.perform(post(base+"/withdraw").principal(auth).contentType("application/json").content("{\"protocolVersion\":1,\"requestId\":\"w\",\"data\":{\"revision\":3}}"))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.published").value(false));
        verifyNoInteractions(checks);
    }
    @Test void deleteRequiresCurrentAuthorsUnpublishedRevision() throws Exception {
        var repo=mock(QuickToolMapper.class);
        var mvc=MockMvcBuilders.standaloneSetup(new MyQuickToolsController(repo,mock(QuickToolWeChatCode.class),mock(QuickToolLifecycle.class))).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none")
                .claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        var owner=new QuickToolMapper.Owner("t","c","me");var code="t_"+"x".repeat(22);
        var request=post("/agent/my-tools/"+code+"/delete").principal(auth).contentType("application/json")
                .content("{\"protocolVersion\":1,\"requestId\":\"del\",\"data\":{\"revision\":4}}");
        when(repo.deleteUnpublished(owner,code,4L)).thenReturn(0,1,0);
        mvc.perform(request).andExpect(status().isConflict());
        mvc.perform(request).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.deleted").value(true));
        mvc.perform(request).andExpect(status().isConflict());
    }
    @Test void busyQueueRejectsBeforeCreationButNeverBlocksReceiptReplay(){
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var repo=mock(QuickToolMapper.class);var lifecycle=mock(QuickToolLifecycle.class);
        var create=mock(AgentTaskCreationOperationService.class);var assign=mock(PublishedToolAssignment.class);
        var orders=new PublishedToolOrders(db,create,assign,repo,lifecycle);
        var actor=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","me");
        var code="t_"+"x".repeat(22);var sha=PublishedToolOrders.draftSha(code,1,"{}");
        var request=cn.jia.agent.position.PositionSkillService.hash(SkillCanonicalJson.write(List.of(sha,"sample")));
        when(db.queryForMap(anyString(),anyString())).thenReturn(Map.of("request_sha",request),Map.of("request_sha",request,"task_id","prior","price_wen",12L));
        when(repo.lockOwnedDraft(any(),eq(code))).thenReturn(new QuickToolMapper.Draft(code,1,"{}",false,false));
        when(lifecycle.taskTerms(any(),any(),eq(1L))).thenReturn(new PublishedToolOrders.Publication("Tool","result","agent","text/plain",12,null,1,"manual",null,null));
        when(db.queryForList(anyString(),eq("t"),eq("c"),eq("agent"),eq(16))).thenReturn(Collections.nCopies(4,Map.of("owner_jiacn","me")));
        withTransaction(()->{
            var failure=assertThrows(PositionSkillException.class,()->orders.tryDraft(actor,code,UUID.randomUUID().toString(),sha,"sample"));
            assertEquals(429,failure.status());assertEquals("TOOL_QUEUE_BUSY",failure.getMessage());
        },1);
        assertEquals("prior",orders.tryDraft(actor,code,UUID.randomUUID().toString(),sha,"sample").taskId());
        verifyNoInteractions(create,assign);
    }
    private static void withTransaction(Runnable work,int status){
        TransactionSynchronizationManager.initSynchronization();TransactionSynchronizationManager.setActualTransactionActive(true);
        try{work.run();}finally{
            TransactionSynchronizationManager.getSynchronizations().forEach(s->s.afterCompletion(status));
            TransactionSynchronizationManager.clear();
        }
    }
    @Test void stalePageCannotSellLastSlotTwiceAndRollbackReleasesIt(){
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var now=new java.util.concurrent.atomic.AtomicLong();
        var guard=new ToolOrderCapacity(5,16,now::get);
        var a=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","me");
        var b=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer2","t","c","other");
        when(db.queryForList(anyString(),eq("t"),eq("c"),anyString(),eq(16)))
                .thenReturn(Collections.nCopies(15,Map.of("owner_jiacn","prior")));
        withTransaction(()->{
            guard.admit(a,"agent",db).bind("1");
            assertEquals(429,assertThrows(PositionSkillException.class,()->guard.admit(b,"agent",db)).status());
        },1);
        withTransaction(()->guard.admit(a,"agent",db).bind("2"),0);
        withTransaction(()->{
            assertEquals(429,assertThrows(PositionSkillException.class,()->guard.admit(b,"agent",db)).status());
            guard.admit(b,"different",db);
        },1);
        now.addAndGet(2_000_000_000L);
        withTransaction(()->guard.admit(b,"agent",db),1);
    }
    @Test void publishedTaskCountsOnceEvenWhenReadersHaveDifferentSnapshots(){
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var guard=new ToolOrderCapacity(5,16,()->0L);
        var a=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","me");
        withTransaction(()->guard.admit(a,"agent",db).bind("12"),0);
        var rows=new ArrayList<Map<String,Object>>(Collections.nCopies(2,Map.of("owner_jiacn","me")));
        rows.add(Map.of("owner_jiacn","me","task_id","12"));
        when(db.queryForList(anyString(),eq("t"),eq("c"),eq("agent"),eq(16))).thenReturn(rows);
        withTransaction(()->guard.admit(a,"agent",db),1);
        rows.set(2,Map.of("owner_jiacn","me","task_id","13"));
        withTransaction(()->assertThrows(PositionSkillException.class,()->guard.admit(a,"agent",db)),1);
    }
    @Test void submittingOwnerCannotExhaustSharedCapacityAndPermitsReturn(){
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);var guard=new ToolOrderCapacity(5,16);
        var a=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","me");
        var b=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","d","me");
        for(int status:List.of(0,1,0))withTransaction(()->{
            guard.admit(a,"a",db);guard.admit(a,"b",db);
            assertThrows(PositionSkillException.class,()->guard.admit(a,"c",db));
            guard.admit(b,"a",db);guard.admit(b,"b",db);
            guard.admit(new cn.jia.agent.hosting.HostingRentHttp.Actor("p","t","d","other"),"a",db);
            assertThrows(PositionSkillException.class,()->guard.admit(new cn.jia.agent.hosting.HostingRentHttp.Actor("p","t","d","last"),"a",db));
        },status);
    }
    @Test void draftTrialChecksOwnerAndReviewedRevisionBeforeCreatingAnything(){
        var repo=mock(QuickToolMapper.class);var jdbc=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var create=mock(AgentTaskCreationOperationService.class);var assign=mock(PublishedToolAssignment.class);
        var lifecycle=mock(QuickToolLifecycle.class);var orders=new PublishedToolOrders(jdbc,create,assign,repo,lifecycle);
        var code="t_"+"x".repeat(22);var document="{\"operation\":\"task\"}";var sha=PublishedToolOrders.draftSha(code,1,document);
        var owner=new QuickToolMapper.Owner("t","c","me");var actor=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","me");
        var key=UUID.randomUUID().toString();var text="sample";var request=cn.jia.agent.position.PositionSkillService.hash(SkillCanonicalJson.write(List.of(sha,text)));
        when(jdbc.queryForMap(anyString(),anyString())).thenReturn(Map.of("request_sha",request));
        assertEquals(404,assertThrows(PositionSkillException.class,()->orders.tryDraft(actor,code,key,sha,text)).status());
        when(repo.lockOwnedDraft(owner,code)).thenReturn(new QuickToolMapper.Draft(code,2,document,false,false));
        assertEquals(409,assertThrows(PositionSkillException.class,()->orders.tryDraft(actor,code,key,sha,text)).status());
        when(jdbc.queryForMap(anyString(),anyString())).thenReturn(Map.of("request_sha",request,"task_id","original","price_wen",12L));
        assertEquals("original",orders.tryDraft(actor,code,key,sha,text).taskId());
        verifyNoInteractions(create,assign,lifecycle);
    }
    @Test void rejectsRetiredTemplateOperations(){
        for(var op:List.of("none","divide","multiply","add","subtract"))assertThrows(PositionSkillException.class,()->ExecutionQuickToolsController.document(Map.of("title","old","description","old","operation",op)));
    }
    @Test void taskDraftPinsAuthorTermsWithoutIntroducingExecutableOrProviderFields(){
        var page=new HashMap<String,Object>(Map.of("operation","task","title","交付","description","填入要求","agentId","agent-id","skillKey","installed-skill","inputLabel","要求","delivery","一个结果文件","output","file","priceWen",30));
        assertThrows(PositionSkillException.class,()->ExecutionQuickToolsController.document(page));
        page.put("files",Map.of("index.html","<main>ok</main>","style.css","","main.js",""));
        assertTrue(ExecutionQuickToolsController.document(page).contains("\"priceWen\":30"));
        assertEquals("manual",QuickToolContract.acceptanceMode(page));
        page.put("acceptanceMode","auto");assertTrue(QuickToolContract.document(page).contains("\"acceptanceMode\":\"auto\""));
        page.put("acceptanceMode",null);assertThrows(PositionSkillException.class,()->QuickToolContract.document(page));
        page.put("acceptanceMode","automatic");assertThrows(PositionSkillException.class,()->QuickToolContract.document(page));page.remove("acceptanceMode");
        for(var invalid:List.of(-1,1.5,"30")){page.put("priceWen",invalid);assertThrows(PositionSkillException.class,()->ExecutionQuickToolsController.document(page));}
        page.put("priceWen",0);page.put("endpoint","external");assertThrows(PositionSkillException.class,()->ExecutionQuickToolsController.document(page));
        assertFalse(QuickToolContract.LOCAL.contains("task"));
        assertEquals("draftOnly",((Map<?,?>)QuickToolContract.describe().get("task")).get("mode"));
    }
    @Test void fileMimeIsAdvertisedValidatedAndFrozenForDraftTrialAndPublication(){
        var page=new HashMap<String,Object>(Map.of("operation","task","title","交付","description","填入要求",
                "agentId","agent-id","skillKey","installed-skill","inputLabel","要求","delivery","一个结果文件",
                "output","file","priceWen",0,"files",Map.of("index.html","<main>ok</main>","style.css","","main.js","")));
        var repo=mock(QuickToolMapper.class);var checks=mock(QuickToolPublicationCheck.class);
        var lifecycle=new QuickToolLifecycle(repo,checks,true);var owner=new QuickToolMapper.Owner("t","c","me");
        var code="t_"+"x".repeat(22);
        var mimeField=(Map<?,?>)((Map<?,?>)QuickToolContract.describe(true).get("task")).get("outputMimeType");
        assertEquals("file",mimeField.get("appliesTo"));
        assertEquals("application/octet-stream",lifecycle.taskTerms(owner,page,1).mime());
        page.put("output","image");
        assertEquals("image/png",lifecycle.taskTerms(owner,page,1).mime());
        page.put("outputMimeType","application/pdf");
        assertThrows(PositionSkillException.class,()->QuickToolContract.document(page));
        page.put("output","file");
        for(var mime:(List<?>)mimeField.get("values")){
            page.put("outputMimeType",mime);
            assertEquals(mime,lifecycle.taskTerms(owner,page,1).mime());
            assertDoesNotThrow(()->QuickToolContract.document(page));
        }
        for(var invalid:Arrays.asList(null,"","text/html","image/svg+xml","application/pdf;foo=bar",List.of("application/pdf"))){
            page.put("outputMimeType",invalid);
            assertEquals("INVALID_TOOL_OUTPUT_MIME_TYPE",assertThrows(PositionSkillException.class,
                    ()->QuickToolContract.document(page)).getMessage());
        }
        page.put("outputMimeType","application/pdf");
        var source=QuickToolContract.document(page);
        when(repo.owned(owner,code)).thenReturn(new QuickToolMapper.Draft(code,1,source,false,false));
        var frozen=org.mockito.ArgumentCaptor.forClass(String.class);
        lifecycle.publish(owner,code,1,false);
        verify(repo).publishTask(eq(owner),eq(code),eq(1L),eq(false),frozen.capture(),anyLong());
        var snapshot=tools.jackson.databind.json.JsonMapper.builder().build().readValue(frozen.getValue(),PublishedToolOrders.Publication.class);
        assertEquals("application/pdf",snapshot.mime());
        assertEquals(2,snapshot.revision());
    }
    @Test void beingTheAuthorsOwnAgentDoesNotConferPublicAvailability(){
        var agents=mock(cn.jia.agent.dao.AgentExternalServicePolicyDao.class);var installs=mock(InstalledSkillDescriptorLookup.class);
        when(agents.selected("t","c","me",List.of("a"),true)).thenReturn(List.of(new cn.jia.agent.dao.AgentExternalServicePolicyDao.QuoteIdentity("a","me",42,0L)));
        var check=new QuickToolPublicationCheck(agents,installs);var owner=new QuickToolMapper.Owner("t","c","me");var doc=Map.of("agentId","a","skillKey","s");
        assertEquals("EXECUTOR_NOT_PUBLIC",assertThrows(PositionSkillException.class,()->check.requireCandidate(owner,doc)).getMessage());verifyNoInteractions(installs);
        when(agents.latestForUpdate("t","c","a",42)).thenReturn(new cn.jia.agent.entity.AgentExternalServicePolicyEntity().setEnabled(true).setProviderOwnerJiacn("me"));
        when(installs.readCurrent(new SkillCapabilityLookup.Scope("t","c","me","a"))).thenReturn(new InstalledSkillDescriptorLookup.Snapshot(List.of()));
        assertEquals("PUBLISHED_SKILL_UNAVAILABLE",assertThrows(PositionSkillException.class,()->check.requireCandidate(owner,doc)).getMessage());
    }
    @Test void cannotMintWithoutPublishedCodeOrConfiguredMiniProgram(){
        assertThrows(PositionSkillException.class,()->new QuickToolWeChatCode((app,page,scene,transparent)->{throw new cn.jia.wx.service.MiniProgramCodes.Unavailable("WECHAT_MINIPROGRAM_NOT_CONFIGURED");}).image("t_"+"0".repeat(22)));
        var repo=mock(QuickToolMapper.class);var api=new PublicQuickToolsController(repo);
        assertEquals(404,api.read("bad").getStatusCode().value());verifyNoInteractions(repo);
        assertEquals(404,api.read("t_"+"0".repeat(22)).getStatusCode().value());verify(repo).published("t_"+"0".repeat(22));verifyNoMoreInteractions(repo);
    }
    @Test void publishedDocumentIsAnObjectOnTheHttpWire() throws Exception {
        var repo=mock(QuickToolMapper.class);var code="t_"+"x".repeat(22);
        when(repo.published(code)).thenReturn("{\"title\":\"split\",\"operation\":\"code\",\"files\":{\"index.html\":\"hello\"}}");
        MockMvcBuilders.standaloneSetup(new PublicQuickToolsController(repo)).build()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/public-tools/"+code))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.title").value("split"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.operation").value("code"));
    }
    @Test void publicPageProvidesConfirmationDigestButNotPrivateInstallation() throws Exception {
        var repo=mock(QuickToolMapper.class);var code="t_"+"x".repeat(22);
        when(repo.published(code)).thenReturn("{\"priceWen\":12,\"publication\":{\"instruction\":{\"installationId\":\"private\"}}}");
        MockMvcBuilders.standaloneSetup(new PublicQuickToolsController(repo)).build()
            .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/public-tools/"+code))
            .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.publication").doesNotExist())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.publicationSha").isString());
    }
    @Test void privateRunAndMatchingOwnerAreNecessaryEvenWithASelectedSkill() throws Exception {
        var exec=mock(SkillExecutionService.class);var tools=mock(QuickToolMapper.class);var makers=mock(ToolMakerInstallation.class);
        var mvc=MockMvcBuilders.standaloneSetup(new ExecutionQuickToolsController(exec,tools,makers,mock(PrivateToolCallReceipts.class),new QuickToolWeChatCode((app,page,scene,transparent)->{throw new cn.jia.wx.service.MiniProgramCodes.Unavailable("WECHAT_MINIPROGRAM_NOT_CONFIGURED");}), mock(QuickToolLifecycle.class))).build();
        var identity=new AgentRuntimeAuthentication.Scope("tenant","client","owner","agent","instance");var principal=mock(AgentRuntimeAuthentication.class);when(principal.isAuthenticated()).thenReturn(true);when(principal.getPrincipal()).thenReturn(identity);when(principal.getDetails()).thenReturn(new AgentRuntimeAuthenticationService.Proof(identity,"install","host",1,"digest",1,1));
        var actor=new RuntimeScope("tenant","client","owner","agent","instance");List<Map<String,Object>> rows=List.of(Map.of("skill",Map.of("key","tool-maker","installationId","one")));
        var live=new AtomicReference<>(new SkillExecutionService.RunningSkills(actor,"install","host",rows,true));
        doAnswer(i->i.<Function<SkillExecutionService.RunningSkills,Object>>getArgument(5).apply(live.get())).when(exec).withRunningSkills(eq(actor),eq("e"),eq("r"),any(),anyString(),any());
        var req=post("/internal/agent/executions/e/runs/r/business/quick-tools/lookup").principal(principal).contentType("application/json").content("{\"protocolVersion\":1,\"requestId\":\"r\",\"data\":{\"snapshotSha256\":\""+"a".repeat(64)+"\",\"fence\":{\"version\":\"1\",\"token\":\"fixture\"},\"payload\":{}}}");
        mvc.perform(req).andExpect(status().isOk());verify(tools).mine(new QuickToolMapper.Owner("tenant","client","owner"));
        live.set(new SkillExecutionService.RunningSkills(actor,"install","host",rows,false));mvc.perform(req).andExpect(status().isForbidden());
        live.set(new SkillExecutionService.RunningSkills(new RuntimeScope("tenant","client","other","agent","instance","owner"),"install","host",rows,true));mvc.perform(req).andExpect(status().isForbidden());verifyNoMoreInteractions(tools);
    }
    @Test void burstWaitsOutsideTransactionsAndRejectsDuplicateWithoutClaimingNoOrder() throws Exception {
        var window=new ToolSubmissionWindow(1,2,3000);
        var a=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","u");
        var held=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        var thread=new AtomicReference<Thread>();
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var first=pool.submit(()->window.submit(a,"a",()->{
                held.countDown();try{release.await(5,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException e){throw new AssertionError(e);}
                return 1;},()->-1));
            try{
                assertTrue(held.await(2,java.util.concurrent.TimeUnit.SECONDS));
                var next=pool.submit(()->{thread.set(Thread.currentThread());return window.submit(a,"b",()->2,()->-1);});
                long stop=System.nanoTime()+2_000_000_000L;
                while((thread.get()==null||thread.get().getState()!=Thread.State.TIMED_WAITING)&&System.nanoTime()<stop)Thread.sleep(1);
                assertEquals(409,assertThrows(PositionSkillException.class,()->window.submit(a,"b",()->3,()->-1)).status());
                assertEquals(-1,(int)window.submit(a,"c",()->3,()->-1));
                // A second wait position is available, but not to the same owner or an active transaction.
                var b=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer2","t","c","v");
                TransactionSynchronizationManager.setActualTransactionActive(true);
                try{assertEquals(-1,(int)window.submit(b,"d",()->4,()->-1));}
                finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
                release.countDown();assertEquals(1,first.get().intValue());assertEquals(2,next.get().intValue());
            }finally{release.countDown();}
        }
        assertThrows(IllegalStateException.class,()->window.submit(a,"d",()->{throw new IllegalStateException();},()->-1));
        assertEquals(1,(int)window.submit(a,"d",()->1,()->-1));
    }
    @Test void submissionTimingSeparatesWaitCommitAndRollbackWithoutPayload(){
        for(boolean ok:new boolean[]{true,false}){
            var clock=new java.util.concurrent.atomic.AtomicLong();
            var timing=new ToolSubmissionTiming(()->clock.getAndAdd(1000));
            TransactionSynchronizationManager.initSynchronization();
            try{
                timing.next(ToolSubmissionTiming.Phase.BEGIN);timing.transaction();
                assertTrue(TransactionSynchronizationManager.getSynchronizations().contains(timing));
                timing.next(ToolSubmissionTiming.Phase.CAPACITY);
                if(!ok)timing.failed();
                timing.next(ToolSubmissionTiming.Phase.FINISH);timing.beforeCompletion();
                clock.addAndGet(4000);
                if(ok)timing.afterCommit();
                timing.afterCompletion(ok?0:1);
                var line=timing.summary(ok?"ok":"rejected_429");
                assertTrue(line.contains("WINDOW=1, BEGIN=1, IDEMPOTENCY=1, CAPACITY=1, FINISH=1"));
                assertTrue(line.contains(ok?"COMMIT=5, AFTER_COMMIT=1":"ROLLBACK=5"));
                assertTrue(line.contains(ok?"last=RELEASE":"last=CAPACITY"));
                assertEquals(ok,line.contains("COMMIT="));
            }finally{TransactionSynchronizationManager.clearSynchronization();}
        }
    }
    @Test void saturatedReadOnlyReplayChecksRequestAndNeverCreates(){
        var jdbc=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var orders=new PublishedToolOrders(jdbc,null,null,null,null);
        var a=new cn.jia.agent.hosting.HostingRentHttp.Actor("payer","t","c","u");
        String code="t_"+"x".repeat(22),sha="a".repeat(64),key=UUID.randomUUID().toString();
        var op=PublishedToolOrders.operation(a,code,key,sha,"go",false);
        assertNotEquals(op,PublishedToolOrders.operation(a,code,key,sha,"go",true));
        assertEquals(429,assertThrows(PositionSkillException.class,()->orders.replayOnly(a,code,key,sha,"go",false,List.of(),true)).status());
        var request=cn.jia.agent.position.PositionSkillService.hash(SkillCanonicalJson.write(List.of(sha,"go")));
        when(jdbc.queryForList(anyString(),eq(op))).thenReturn(List.of(Map.of("request_sha",request,"task_id","original","price_wen",12L)));
        assertEquals("original",orders.replayOnly(a,code,key,sha,"go",false,List.of(),false).taskId());
        assertEquals(409,assertThrows(PositionSkillException.class,()->orders.replayOnly(a,code,key,sha,"go",false,List.of(),true)).status());
        verify(jdbc,times(3)).queryForList(anyString(),eq(op));verifyNoMoreInteractions(jdbc);
    }
}
