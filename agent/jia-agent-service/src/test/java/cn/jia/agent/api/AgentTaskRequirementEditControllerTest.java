package cn.jia.agent.api;

import cn.jia.agent.service.AgentTaskRequirementEditService;
import cn.jia.core.context.EsContext;
import cn.jia.core.context.EsContextHolder;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.Instant;
import java.util.List;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentTaskRequirementEditControllerTest {
    AgentTaskRequirementEditService service;MockMvc mvc;
    @BeforeEach void setup() {
        service=mock(AgentTaskRequirementEditService.class);
        mvc=MockMvcBuilders.standaloneSetup(new AgentTaskRequirementEditController(service))
                .setControllerAdvice(new cn.jia.core.config.ApiEnvelopeAdvice(),new cn.jia.core.config.ApiRequestEnvelopeAdvice(),new cn.jia.core.config.ExceptionHandlerAdvice())
                .addFilters(new cn.jia.core.filter.RequestIdFilter()).build();
        var context=new EsContext();context.setTenantId("0");context.setClientId("client");context.setJiacn("owner");EsContextHolder.setContext(context);
    }
    @AfterEach void cleanup() { EsContextHolder.clearContext(); }
    JwtAuthenticationToken owner() {
        return new JwtAuthenticationToken(Jwt.withTokenValue("test").header("alg","RS256").subject("owner")
                .claim("jiacn","owner").claim("client_id","client").claim("tenant_id","0")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build(), List.of());
    }
    String body(String version) { return "{\"protocolVersion\":1,\"requestId\":\"edit-test\",\"data\":{\"expectedTaskVersion\":"+version+",\"expectedRequirementRevision\":\"1\",\"title\":\"事项标题\",\"description\":\"需求\",\"attachments\":[{\"fileId\":\"file\",\"version\":1}]}}"; }
    String fixtureBody() throws Exception {
        try (var in=getClass().getResourceAsStream("/contracts/matter-requirement-edit-v1.json")) {
            var json=tools.jackson.databind.json.JsonMapper.builder().build();
            return json.writeValueAsString(json.readTree(in).get("request").get("body"));
        }
    }
    @Test void saveUsesQEnvelopeAndCanonicalLongStrings() throws Exception {
        when(service.save(any(),eq("1"),eq("edit-key"),any())).thenReturn(new AgentTaskRequirementEditService.View("1","1","2","事项标题","需求",List.of(new AgentTaskRequirementEditService.Attachment("file",1))));
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","edit-key")
                .contentType(MediaType.APPLICATION_JSON).content(fixtureBody()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","private, no-store"))
                .andExpect(jsonPath("$.protocolVersion").value(1)).andExpect(jsonPath("$.data.taskVersion").value("1"))
                .andExpect(jsonPath("$.data.requirementRevision").value("2")).andExpect(jsonPath("$.data.attachments[0].version").value(1));
    }
    @Test void materialOnlyEmptyDescriptionReachesTheBusinessServiceUnchanged() throws Exception {
        var view=new AgentTaskRequirementEditService.View("1","1","2","Title","",List.of(new AgentTaskRequirementEditService.Attachment("file",1)));
        when(service.save(any(),eq("1"),eq("edit-key"),any())).thenReturn(view);
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","edit-key")
                .contentType(MediaType.APPLICATION_JSON).content("{\"protocolVersion\":1,\"requestId\":\"materials-empty\",\"data\":{\"expectedTaskVersion\":\"0\",\"expectedRequirementRevision\":\"1\",\"title\":\"Title\",\"description\":\"\",\"attachments\":[{\"fileId\":\"file\",\"version\":1}]}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.description").value(""));
        verify(service).save(any(),eq("1"),eq("edit-key"),argThat(c->"".equals(c.description()) && c.attachments().getFirst().version()==1));
    }
    @Test void unauthenticatedAndNumericVersionsAreNotAccepted() throws Exception {
        mvc.perform(get("/agent/tasks/1/requirements/edit")).andExpect(status().isUnauthorized());
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","edit-key")
                .contentType(MediaType.APPLICATION_JSON).content(body("0"))).andExpect(status().isBadRequest());
        verify(service,never()).save(any(),anyString(),anyString(),any());
    }
    @Test void unauthenticatedJwtIsRejected() throws Exception {
        mvc.perform(get("/agent/tasks/1/requirements/edit").principal(new JwtAuthenticationToken(owner().getToken())))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void concurrentStateChangeIs409NotSuccess() throws Exception {
        when(service.save(any(),anyString(),anyString(),any())).thenThrow(new AgentTaskRequirementEditService.Failure(AgentTaskRequirementEditService.Reason.NOT_EDITABLE));
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","edit-key")
                .contentType(MediaType.APPLICATION_JSON).content(body("\"0\""))).andExpect(status().isConflict());
    }
    @Test void resultQueryUsesOriginalOperationAndNeverCallsSave() throws Exception {
        when(service.readSaved(any(),eq("1"),eq("original-key"))).thenReturn(new AgentTaskRequirementEditService.View("1","0","1","事项标题","需求",List.of()));
        mvc.perform(get("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","original-key"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.taskVersion").value("0"));
        verify(service).readSaved(any(),eq("1"),eq("original-key"));
        verify(service,never()).read(any(),anyString());verify(service,never()).save(any(),anyString(),anyString(),any());
    }

    String scope() {
        return """
                {"schemaVersion":"CONFIRMED_SCOPE_V1","workItems":[{"itemId":"w1","capabilityId":"text.summary",
                "capabilityVersion":"1","parameters":{},"deliverables":{"words":{"type":"INTEGER","unit":"unit/words","value":"800"}},
                "inputRefs":["file@1"],"dependsOn":[]}],"acceptanceText":"交付一份800字摘要"}
                """;
    }
    String withScope(String payload) {
        String original=body("\"0\"");return original.substring(0,original.length()-2)+",\"scopeConfirmation\":"+payload+"}}";
    }
    @Test void explicitStructuredConfirmationUsesTheExistingSaveAndReturnsBusinessScope() throws Exception {
        var json=tools.jackson.databind.json.JsonMapper.builder().build();
        var payload=json.readValue(scope(),cn.jia.agent.requirement.ConfirmedScope.Payload.class);
        when(service.save(any(),eq("1"),eq("scope-key"),any())).thenReturn(new AgentTaskRequirementEditService.View(
                "1","1","2","事项标题","需求",List.of(new AgentTaskRequirementEditService.Attachment("file",1)),payload));
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","scope-key")
                .contentType(MediaType.APPLICATION_JSON).content(withScope(scope())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.confirmedScope.workItems[0].deliverables.words.value").value("800"));
        verify(service).save(any(),eq("1"),eq("scope-key"),argThat(c->payload.equals(c.scopeConfirmation())));
    }
    @Test void sameStructuredWireFixtureDrivesDiscoveryAndConfirmation() throws Exception {
        var json=tools.jackson.databind.json.JsonMapper.builder().build();
        try(var in=getClass().getResourceAsStream("/contracts/matter-requirement-scope-v1.json")) {
            var wire=json.readTree(in);
            var before=json.treeToValue(wire.at("/read/response/data"),AgentTaskRequirementEditService.View.class);
            var after=json.treeToValue(wire.at("/save/response/data"),AgentTaskRequirementEditService.View.class);
            when(service.readForScope(any(),eq("1"))).thenReturn(before);
            when(service.save(any(),eq("1"),eq("scope-fixture"),any())).thenReturn(after);
            mvc.perform(get("/agent/tasks/1/requirements/edit").param("includeScopeOptions","true").principal(owner()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.scopeOptions[0].fields['deliverables.words'].unit").value("unit/words"));
            mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","scope-fixture")
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(wire.at("/save/body"))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.confirmedScope.acceptanceText").value(after.confirmedScope().acceptanceText()));
            verify(service).save(any(),eq("1"),eq("scope-fixture"),argThat(c->after.confirmedScope().equals(c.scopeConfirmation())));
        }
    }
    @Test void malformedEnvelopeKeepsProtocolErrorInsteadOfServiceUnavailable() throws Exception {
        mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","scope-key")
                .contentType(MediaType.APPLICATION_JSON).content(withScope(scope()).replace("\"protocolVersion\":1","\"protocolVersion\":2")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROTOCOL_UNSUPPORTED_VERSION"));
        verifyNoInteractions(service);
    }
    @Test void malformedScopeOrAuthorityClaimsCannotBeCoercedOrSilentlyDiscarded() throws Exception {
        for(String payload:List.of("null","true",scope().replace("\"800\"","800"),
                scope().replace("\"acceptanceText\":","\"amountWen\":\"1\",\"acceptanceText\":"),
                scope().replace("\"itemId\":\"w1\"","\"itemId\":1"),
                scope().replace("\"inputRefs\":[\"file@1\"]","\"inputRefs\":[null]"),
                scope().replace("\"value\":\"800\"","\"value\":\"800\",\"value\":\"900\""),
                scope().replace("\"dependsOn\":[]","\"dependsOn\":[\"w1\"]"))) {
            mvc.perform(put("/agent/tasks/1/requirements/edit").principal(owner()).header("Idempotency-Key","scope-key")
                    .contentType(MediaType.APPLICATION_JSON).content(withScope(payload))).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

}
