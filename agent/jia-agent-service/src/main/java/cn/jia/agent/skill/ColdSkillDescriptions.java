package cn.jia.agent.skill;

import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Carries only the server-resolved scope that actually missed; never an authorization snapshot. */
public final class ColdSkillDescriptions extends RuntimeException {
    private final SkillCapabilityLookup.Scope scope;
    ColdSkillDescriptions(SkillCapabilityLookup.Scope scope, SkillMarketplaceException cause) {
        super(cause); this.scope = scope;
    }
    /** Call outside the proxied order transaction. Only a proven cache miss may retry, once. */
    public static <T> T prepareOnMiss(InstalledSkillDescriptorLookup lookup, Supplier<T> order) {
        try { return order.get(); }
        catch (InstalledSkillDescriptorLookup.SourceUnavailable failure) {
            if (!(failure.getCause() instanceof ColdSkillDescriptions cold)
                    || TransactionSynchronizationManager.isActualTransactionActive()) throw failure;
            return lookup.withPreparedRead(cold.scope, order);
        }
    }
}
