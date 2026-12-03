package cn.jia.economy.service.impl;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.FixedOfferAvailability;
import org.springframework.stereotype.Service;

@Service
public class FixedOfferAvailabilityService implements FixedOfferAvailability {
    private final EconomyPreviewGate gate;
    public FixedOfferAvailabilityService(EconomyPreviewGate gate){this.gate=gate;}
    public boolean available(EconomyScope scope){return gate.allows(scope.tenantId(),scope.clientId());}
}
