package cn.jia.agent.service.recommendation;

import cn.jia.agent.service.*;
import cn.jia.economy.task.*;
import java.util.List;
import static org.mockito.Mockito.*;

public final class CommissionQuoteFixture {
    public static IndependentTaskQuotes quotes(AgentTaskMutationTransaction roots, TaskQuoteBatches batches,
            AgentTaskRequirementSnapshotService requirements,AgentTaskExecutionGrantService grants,TaskBillingService billing) {
        var policies=mock(AgentExternalServicePolicyService.class);
        when(policies.quoteTargets(any(),anyString(),eq(List.of("agent")),anyBoolean())).thenReturn(
                List.of(new AgentExternalServicePolicyService.QuoteTarget("agent","owner",1,0)));
        var intents=new TaskQuoteIntentService(roots,batches,requirements,grants,policies,mock(RecommendationMaterials.class));
        return new IndependentTaskQuotes(intents,new CandidateGroupOffers(mock(GroupBudgetQuotes.class),billing,org.mockito.Mockito.mock(cn.jia.agent.hosting.HostingRentWorkAdmission.class)),null,null);
    }
}
