package cn.jia.agent.skill;

import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

class ColdSkillDescriptionsTest {
    private final SkillCapabilityLookup.Scope provider = new SkillCapabilityLookup.Scope("tenant","client","provider","agent");
    private final AtomicInteger preps = new AtomicInteger();
    private final InstalledSkillDescriptorLookup lookup = scope -> {
        assertEquals(provider,scope);assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        preps.incrementAndGet();return new InstalledSkillDescriptorLookup.Snapshot(List.of());
    };
    private final InstalledSkillDescriptorLookup.SourceUnavailable cold = new InstalledSkillDescriptorLookup.SourceUnavailable(
            new ColdSkillDescriptions(provider,new SkillMarketplaceException(503,"SKILL_PACKAGE_PREPARE_IN_TRANSACTION")));
    @Test void hotAndReceiptPathsDoNotPrepare() {
        assertEquals("receipt",ColdSkillDescriptions.prepareOnMiss(lookup,()->"receipt"));assertEquals(0,preps.get());
    }
    @Test void retriesOnceOutsideTransactionWithObservedProvider() {
        var attempts=new AtomicInteger();assertEquals("receipt",ColdSkillDescriptions.prepareOnMiss(lookup,()->{
            if(attempts.incrementAndGet()==1)throw cold;return "receipt";
        }));assertEquals(2,attempts.get());assertEquals(1,preps.get());
        assertSame(cold,assertThrows(InstalledSkillDescriptorLookup.SourceUnavailable.class,()->ColdSkillDescriptions.prepareOnMiss(lookup,()->{throw cold;})));
        assertEquals(2,preps.get());
    }
    @Test void doesNotRecoverUnrelatedFailuresOrAnAmbientTransaction() {
        var other=new InstalledSkillDescriptorLookup.SourceUnavailable();assertSame(other,assertThrows(other.getClass(),()->ColdSkillDescriptions.prepareOnMiss(lookup,()->{throw other;})));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try { assertSame(cold,assertThrows(cold.getClass(),()->ColdSkillDescriptions.prepareOnMiss(lookup,()->{throw cold;}))); }
        finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        assertEquals(0,preps.get());
    }
}
