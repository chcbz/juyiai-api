package cn.jia.agent.skill;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.agent.service.*;
import cn.jia.agent.entity.skill.*;
import cn.jia.economy.service.skill.*;
import cn.jia.economy.mapper.*;
import cn.jia.agent.mapper.skill.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SkillManagementRecommendationTest {
    static final HostingRentHttp.Actor ACTOR=new HostingRentHttp.Actor("user","0","client","owner");
    static List<AgentTaskAssigneeCandidateDTO> candidates(String... ids) {
        return Arrays.stream(ids).map(id->new AgentTaskAssigneeCandidateDTO(
                new AgentTaskTargetSummaryDTO(id,id,null,true,"online"),List.of(),"owner")).toList();
    }
    static final String HASH="a".repeat(64);
    @SuppressWarnings("unchecked") static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p=mock(ObjectProvider.class);when(p.getIfAvailable()).thenReturn(value);when(p.getObject()).thenReturn(value);return p;
    }
    static class Fixture {
        final SkillTradeService trade=mock(SkillTradeService.class);
        final SkillManagementMapper db=mock(SkillManagementMapper.class);
        final SkillCatalogMapper market=mock(SkillCatalogMapper.class);
        final AgentRuntimeDao runtimes=mock(AgentRuntimeDao.class);
        final SkillAgentVersions versions=mock(SkillAgentVersions.class);
        final SkillMarketplaceService marketplace=mock(SkillMarketplaceService.class);
        final AgentRuntimeAuthenticationService auth=mock(AgentRuntimeAuthenticationService.class);
        final SkillCapabilityLookup catalog=mock(SkillCapabilityLookup.class);
        final SkillPackages packages=mock(SkillPackages.class);
        final SkillInstallCommandWriter writer=mock(SkillInstallCommandWriter.class);
        final AgentManagedSessionLookup sessions=mock(AgentManagedSessionLookup.class);
        final SkillManagementService service;
        final Map<String,SkillManagedStateEntity> states=new HashMap<>();
        final Map<String,SkillInstallationAuthorizationEntity> authorizations=new HashMap<>();
        SkillManagementMapper.RecommendationProduct product=new SkillManagementMapper.RecommendationProduct("spv_vision","product",null,null,"识图","读取图片文字");
        final Map<String,AgentRuntimeAuthenticationService.Proof> proofs=new HashMap<>();
        final String tenant;
        Fixture() { this(ACTOR.tenantId()); }
        Fixture(String tenant) {
            this.tenant=tenant;
            when(auth.currentRegisteredProofs(eq(tenant),eq("client"),anySet())).thenAnswer(c->{var result=new HashMap<>(proofs);result.keySet().retainAll(c.<Set<String>>getArgument(2));return result;});
            when(db.recommendationProducts(eq(tenant),eq("client"),anyList())).thenAnswer(call->call.<List<String>>getArgument(2).contains(product.installedVersionId())?List.of(product):List.of());
            when(db.activeRecommendationStates(eq(tenant),eq("client"),anyList())).thenAnswer(call ->
                    call.<List<String>>getArgument(2).stream().map(states::get).filter(Objects::nonNull).toList());
            when(db.activeRecommendationAuthorizations(eq(tenant),eq("client"),anyList())).thenAnswer(call ->
                    call.<List<String>>getArgument(2).stream().map(authorizations::get).filter(Objects::nonNull).toList());
            var tx=mock(PlatformTransactionManager.class);when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            service=new SkillManagementService(db,market,mock(SkillInstallationMapper.class),marketplace,trade,versions,
                    runtimes,mock(AgentRuntimeV1InstallationDao.class),auth,mock(AgentIdentityService.class),
                    provider(packages),provider(writer),provider(sessions),provider(catalog),tx,mock(cn.jia.agent.hosting.HostingRentWorkAdmission.class),mock(PublishedCapabilityQuoteSpecs.class),
                    new cn.jia.core.security.FixedTenantAdmissionPolicy(tenant,"client"));
        }
        void installed(String agent) {
            var state=new SkillManagedStateEntity().setActiveInstallationId("si_"+agent).setSkillKey("vision")
                    .setDesiredEnabled(true).setAdmissionEnabled(false).setSkillRevision(1L).setActivePolicyRevision(1L);
            states.put(agent,state.setAgentId(agent));
            var authorization=new SkillInstallationAuthorizationEntity().setInstallationId("si_"+agent)
                    .setRuntimeInstallationId("rt_"+agent).setRuntimeHostId("host")
                    .setPackageJson("{\"skillInstallationId\":\"si_"+agent+"\",\"productVersionId\":\"spv_vision\",\"skillVersion\":\"1.0.0\",\"packageSha256\":\""+HASH+"\",\"manifestSha256\":null,\"byteLength\":\"1\",\"kind\":\"INSTRUCTION\"}");
            authorizations.put(agent,authorization);
            var proof=new AgentRuntimeAuthenticationService.Proof(new AgentRuntimeAuthentication.Scope(tenant,"client","owner",agent,"instance"),"rt_"+agent,"host",1L,HASH,1L,1L);
            proofs.put(agent,proof);when(auth.currentRegisteredProof(tenant,"client",agent)).thenReturn(proof);
            when(catalog.lookup(eq(new SkillCapabilityLookup.Scope(tenant,"client","owner",agent)),any()))
                    .thenReturn(view(agent,1L,SkillCapabilityLookup.Readiness.NOT_EXECUTABLE));
        }
        SkillCapabilityLookup.View view(String agent,long at,SkillCapabilityLookup.Readiness state) {
            var fact=new SkillCapabilityLookup.RuntimeSkill("vision","1.0.0",HASH,null,null,state,null,null,null,
                    "si_"+agent,"spv_vision","INSTRUCTION","1",true,at);
            return new SkillCapabilityLookup.View(SkillCapabilityLookup.State.AVAILABLE,"session",new AgentManagedSessionLookup.SessionFence("rt_"+agent,"host","instance",1L),new SkillCapabilityLookup.Catalog("1",List.of(fact)));
        }
    }
    @Test void ownerListReadsEntitlementsOnceAndKeepsLegacyEvidenceWithinEachSkill() {
        var f=new Fixture("grey");var actor=new HostingRentHttp.Actor("user","grey","client","owner");
        when(f.marketplace.available(actor)).thenReturn(true);
        when(f.versions.readOwned(actor,"agent")).thenReturn(1L);
        when(f.runtimes.findInScope("grey","client","agent")).thenReturn(new AgentRuntimeEntity()
                .setRuntimeInstallationId("runtime").setRuntimeHostId("host"));
        when(f.auth.currentRegisteredProof("grey","client","agent")).thenThrow(new IllegalArgumentException("offline"));
        when(f.market.selectEntitlementsByAgent("grey","client","agent")).thenReturn(List.of(
                new SkillEntitlementEntity().setSkillKey("text").setInstallationId("si_text"),
                new SkillEntitlementEntity().setSkillKey("image").setInstallationId("si_image"),
                new SkillEntitlementEntity().setSkillKey("image").setInstallationId("si_legacy")));
        for(String id:List.of("si_text","si_image")) when(f.db.findAuthorization("grey","client",id))
                .thenReturn(new SkillInstallationAuthorizationEntity().setInstallationId(id));
        var rows=((List<?>)f.service.skills(actor,"agent",false).get("items")).stream().map(SkillManagementCodec::object).toList();
        assertEquals(List.of("image","text"),rows.stream().map(row->row.get("skillKey")).toList());
        for(var row:rows) {
            assertNull(row.get("installed"));assertEquals(List.of("VIEW"),row.get("allowedActions"));
            String reason="image".equals(row.get("skillKey"))?"INTEGRITY_UNPROVEN":"PUBLICATION_UNAVAILABLE";
            assertEquals(List.of(Map.of("action","INSTALL","reasonCode",reason)),row.get("deniedActions"));
        }
        verify(f.market).selectEntitlementsByAgent("grey","client","agent");
        verifyNoInteractions(f.trade,f.writer,f.packages);
    }
    @Test void admittedReadAndIndexDoNotRequireInstallTransportOrEnableWrites() {
        var f=new Fixture("grey");f.installed("a");
        var actor=new HostingRentHttp.Actor("user","grey","client","owner");
        var online=f.service.recommendationSkills(actor,candidates("a")).get("a");
        assertTrue(online.getFirst().available());
        assertEquals(online,f.service.indexableSkillPurposes("grey","client","a"));
        verifyNoInteractions(f.marketplace,f.trade,f.writer,f.packages,f.versions);
        assertTrue(f.service.citableSkillPurposes("grey","client","a").isEmpty());
        assertEquals(503,assertThrows(SkillMarketplaceException.class,()->f.service.skills(actor,"a",false)).status());
        f.authorizations.clear();
        assertTrue(f.service.indexableSkillPurposes("grey","client","a").isEmpty());
        assertTrue(f.service.recommendationSkills(actor,candidates("a")).get("a").isEmpty());
    }
    @Test void partitionMismatchStopsBeforeAnyCandidateOrCatalogRead() {
        var f=new Fixture("grey");
        for(var actor:List.of(ACTOR,new HostingRentHttp.Actor("user","grey","other","owner"))) {
            assertThrows(IllegalArgumentException.class,()->f.service.recommendationSkills(actor,candidates("a")));
            assertThrows(IllegalArgumentException.class,()->f.service.indexableSkillPurposes(actor.tenantId(),actor.clientId(),"a"));
        }
        verifyNoInteractions(f.db,f.auth,f.catalog,f.marketplace);
    }
    @Test void storageOutageIsNotAnEmptyInstallationList() {
        var f=new Fixture();
        when(f.db.activeRecommendationStates("0","client",List.of("a"))).thenThrow(new IllegalStateException("storage"));
        assertThrows(IllegalStateException.class,()->f.service.recommendationSkills(ACTOR,candidates("a")));
    }
    @Test void emptySkillsAvoidCatalogProductsAndVersionLookupsAfterCandidateAuthority() {
        var f=new Fixture();
        assertEquals(Map.of("agent",List.of()),f.service.recommendationSkills(ACTOR,candidates("agent")));
        verifyNoInteractions(f.versions);verify(f.db,never()).products(anyString(),anyString());
        verifyNoInteractions(f.auth,f.catalog,f.packages,f.writer,f.market,f.sessions);
    }
    @Test void emptyInstallationsRequireOnlyOneStateReadPerBoundedCandidateBatch() {
        var f=new Fixture();
        var ids=java.util.stream.IntStream.range(0,129).mapToObj(i->"agent"+i).toList();
        var result=f.service.recommendationSkills(ACTOR,candidates(ids.toArray(String[]::new)));
        assertEquals(129,result.size());
        verify(f.db).activeRecommendationStates("0","client",ids.subList(0,128));
        verify(f.db).activeRecommendationStates("0","client",ids.subList(128,129));
        verify(f.db,never()).activeRecommendationAuthorizations(anyString(),anyString(),anyList());
        verify(f.db,never()).states(anyString(),anyString(),anyString());
    }
    @Test void oneBatchSharesProductsVersionsAndReadsOnlyOneCatalogPerAgent() {
        var f=new Fixture();f.installed("a");f.installed("b");
        var rows=f.service.recommendationSkills(ACTOR,candidates("a","b"));
        assertTrue(rows.get("a").getFirst().available());assertTrue(rows.get("b").getFirst().available());
        assertEquals("识图",rows.get("a").getFirst().title());
        verify(f.db).activeRecommendationStates("0","client",List.of("a","b"));
        verify(f.db).activeRecommendationAuthorizations("0","client",List.of("a","b"));
        verify(f.db).recommendationProducts("0","client",List.of("spv_vision"));verify(f.db,never()).products(anyString(),anyString());verifyNoInteractions(f.market);
        verify(f.auth).currentRegisteredProofs("0","client",Set.of("a","b"));verify(f.auth,never()).currentRegisteredProof(anyString(),anyString(),anyString());
        verify(f.catalog,times(2)).lookup(any(),any());verify(f.db,never()).findAuthorization(anyString(),anyString(),anyString());
        verifyNoInteractions(f.packages,f.writer,f.sessions);
    }
    @Test void distinctInstalledVersionsArePagedWithoutQueryingTheUnrelatedCatalog() {
        var f=new Fixture();var ids=new ArrayList<String>();var versions=new ArrayList<String>();
        for(int i=0;i<129;i++){String agent="agent"+i,version="spv_"+i;ids.add(agent);versions.add(version);f.installed(agent);
            var auth=f.authorizations.get(agent);auth.setPackageJson(auth.getPackageJson().replace("spv_vision",version));}
        when(f.db.recommendationProducts(eq("0"),eq("client"),anyList())).thenAnswer(call->call.<List<String>>getArgument(2).stream().map(v->new SkillManagementMapper.RecommendationProduct(v,"product"+v,v,1L,"title"+v,"description")).toList());
        var rows=f.service.recommendationSkills(ACTOR,candidates(ids.toArray(String[]::new)));
        for(int i=0;i<ids.size();i++) assertEquals("title"+versions.get(i),rows.get(ids.get(i)).getFirst().title());
        verify(f.db).recommendationProducts("0","client",versions.subList(0,128));verify(f.db).recommendationProducts("0","client",versions.subList(128,129));
        verify(f.db,never()).products(anyString(),anyString());verifyNoInteractions(f.market);
    }
    @Test void stableInstallationKeyButNewFactDigestForCatalogEditOrPolicyRevision() {
        var f=new Fixture(); f.installed("a");
        var old=f.service.recommendationSkills(ACTOR,candidates("a")).get("a").getFirst();
        assertTrue(old.evidenceKey().matches("[0-9a-f]{64}"));
        f.product=new SkillManagementMapper.RecommendationProduct("spv_vision","product","new-catalog-version",null,"识图","读取图片文字");
        var edited=f.service.recommendationSkills(ACTOR,candidates("a")).get("a").getFirst();
        assertEquals(old.evidenceKey(),edited.evidenceKey()); assertNotEquals(old.factDigest(),edited.factDigest());
        f.states.get("a").setActivePolicyRevision(2L);
        var policy=f.service.recommendationSkills(ACTOR,candidates("a")).get("a").getFirst();
        assertEquals(edited.evidenceKey(),policy.evidenceKey()); assertNotEquals(edited.factDigest(),policy.factDigest());
    }
    @Test void heartbeatTimestampDoesNotBlanketInvalidateAndNextObservationReloadsFacts() {
        var f=new Fixture();f.installed("a");
        when(f.catalog.lookup(any(),any())).thenReturn(f.view("a",1L,SkillCapabilityLookup.Readiness.NOT_EXECUTABLE),
                f.view("a",2L,SkillCapabilityLookup.Readiness.NOT_EXECUTABLE),f.view("a",3L,SkillCapabilityLookup.Readiness.UNKNOWN));
        var first=f.service.recommendationSkills(ACTOR,candidates("a"));
        assertTrue(first.get("a").getFirst().available());
        assertEquals(first,f.service.recommendationSkills(ACTOR,candidates("a")));
        assertFalse(f.service.recommendationSkills(ACTOR,candidates("a")).get("a").getFirst().available());
        verify(f.db,times(3)).recommendationProducts("0","client",List.of("spv_vision"));verifyNoInteractions(f.market);
    }
    @Test void indexReadsOnlyCurrentProviderConfirmedPublicPurposesWithoutBorrowingAUser(){
        var f=new Fixture();f.installed("a");when(f.marketplace.available("0","client")).thenReturn(true);
        var online=f.service.recommendationSkills(ACTOR,candidates("a")).get("a");
        assertEquals(online,f.service.citableSkillPurposes("0","client","a"));
        f.states.get("a").setDesiredEnabled(false);assertTrue(f.service.citableSkillPurposes("0","client","a").isEmpty());
        f.states.get("a").setDesiredEnabled(true);when(f.catalog.lookup(any(),any())).thenReturn(SkillCapabilityLookup.View.unavailable(SkillCapabilityLookup.State.FENCED));
        assertTrue(f.service.citableSkillPurposes("0","client","a").isEmpty());
        when(f.auth.currentRegisteredProof("0","client","a")).thenThrow(new IllegalArgumentException("offline"));
        assertTrue(f.service.citableSkillPurposes("0","client","a").isEmpty());verifyNoInteractions(f.packages,f.writer,f.trade);
    }
    @Test void fencedCatalogNeverProducesPositiveEvidence() {
        var f=new Fixture();f.installed("a");
        when(f.catalog.lookup(any(),any())).thenReturn(SkillCapabilityLookup.View.unavailable(SkillCapabilityLookup.State.FENCED));
        assertFalse(f.service.recommendationSkills(ACTOR,candidates("a")).get("a").getFirst().available());
        verifyNoInteractions(f.versions); // Candidate discovery owns authorization; management authority is unchanged.

    }
    @Test void withdrawnProductsRemainExcludedInBatchProjection() {
        var f=new Fixture();f.installed("a");when(f.db.recommendationProducts("0","client",List.of("spv_vision"))).thenReturn(List.of());
        assertTrue(f.service.recommendationSkills(ACTOR,candidates("a")).get("a").isEmpty());
    }
    @Test void enabledConfirmedInstructionIsCitableWithoutOpeningExecutableAdmission() {
        assertTrue(SkillManagementService.recommendationEvidenceAvailable("INSTRUCTION",true,false,"NOT_EXECUTABLE"));
        assertFalse(SkillManagementService.recommendationEvidenceAvailable("INSTRUCTION",false,false,"NOT_EXECUTABLE"));
    }
    @Test void instructionWithoutExactLiveCatalogIsNotPositiveEvidence() {
        for(String state:List.of("OFFLINE","UNKNOWN","VERIFYING","VERSION_MISMATCH","CHANGED","DEPENDENCY_MISSING","READY"))
            assertFalse(SkillManagementService.recommendationEvidenceAvailable("INSTRUCTION",true,false,state),state);
    }
    @Test void executableFactsStillRequireEnabledAdmissionAndReadyUnknownKindsAreNotGuessed() {
        assertTrue(SkillManagementService.recommendationEvidenceAvailable("EXECUTABLE",true,true,"READY"));
        assertFalse(SkillManagementService.recommendationEvidenceAvailable("EXECUTABLE",true,false,"READY"));
        assertFalse(SkillManagementService.recommendationEvidenceAvailable("EXECUTABLE",false,true,"READY"));
        assertFalse(SkillManagementService.recommendationEvidenceAvailable("EXECUTABLE",true,true,"DEPENDENCY_MISSING"));
        assertFalse(SkillManagementService.recommendationEvidenceAvailable("UNKNOWN_KIND",true,true,"READY"));
    }

    @Test void externalSkillsUseProviderCatalogWithoutGrantingManagementAuthority() {
        var f=new Fixture();f.installed("external");
        var candidate=new AgentTaskAssigneeCandidateDTO(new AgentTaskTargetSummaryDTO("external","External",null,false,"online"),List.of(),"provider");
        var proof=new AgentRuntimeAuthenticationService.Proof(new AgentRuntimeAuthentication.Scope("0","client","provider","external","instance"),"rt_external","host",1L,HASH,1L,1L);
        when(f.auth.currentRegisteredProof("0","client","external")).thenReturn(proof);
        when(f.catalog.lookup(eq(new SkillCapabilityLookup.Scope("0","client","provider","external")),any()))
                .thenReturn(f.view("external",1L,SkillCapabilityLookup.Readiness.NOT_EXECUTABLE));
        assertTrue(f.service.recommendationSkills(ACTOR,List.of(candidate)).get("external").getFirst().available());
        verify(f.catalog).lookup(eq(new SkillCapabilityLookup.Scope("0","client","provider","external")),any());
        verify(f.catalog,never()).lookup(eq(new SkillCapabilityLookup.Scope("0","client","owner","external")),any());
        verifyNoInteractions(f.versions,f.packages,f.writer,f.sessions);
        var state=f.states.get("external");state.setDesiredEnabled(false);
        assertTrue(f.service.recommendationSkills(ACTOR,List.of(candidate)).get("external").isEmpty());
    }
    @Test void externalProviderMismatchNeverBorrowsAnotherOwnersCatalog() {
        var f=new Fixture();f.installed("external");
        var candidate=new AgentTaskAssigneeCandidateDTO(new AgentTaskTargetSummaryDTO("external","External",null,false,"online"),List.of(),"different-provider");
        assertFalse(f.service.recommendationSkills(ACTOR,List.of(candidate)).get("external").stream().anyMatch(SkillManagementService.RecommendationSkill::available));
        verifyNoInteractions(f.catalog,f.versions);
    }
}
