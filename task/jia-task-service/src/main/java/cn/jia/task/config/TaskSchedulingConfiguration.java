package cn.jia.task.config;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.job.JobRegistry;
import cn.jia.task.mapper.ScheduledWorkMapper;
import cn.jia.task.mapper.CronScheduleMapper;
import cn.jia.task.scheduling.CronScheduleDispatcher;
import cn.jia.task.scheduling.RedisScheduleWakeup;
import cn.jia.task.scheduling.ScheduledWorkStore;
import cn.jia.task.scheduling.TaskSchedulingRuntime;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/** Enabled only with the authorized schema/consumer rollout. No migration or legacy cron activation. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cyf.task.scheduling.enabled", havingValue = "true")
public class TaskSchedulingConfiguration {
    @Bean
    public ScheduledWorkStore scheduledWorkStore(ScheduledWorkMapper mapper, FixedTenantAdmissionPolicy scope,
            PlatformTransactionManager transactions, RedissonClient redis) {
        return new ScheduledWorkStore(mapper, scope, transactions, new RedisScheduleWakeup(redis, scope));
    }

    @Bean
    public CronScheduleDispatcher cronScheduleDispatcher(CronScheduleMapper mapper, ScheduledWorkMapper clock,
            ScheduledWorkStore store, FixedTenantAdmissionPolicy scope, JobRegistry registry,
            PlatformTransactionManager transactions) {
        return new CronScheduleDispatcher(mapper, clock, store, scope, registry, transactions);
    }

    static final class RuntimeEnabled implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment env = context.getEnvironment();
            String fixed = env.getProperty("cyf.security.fixed-tenant.enabled", "false");
            return "false".equalsIgnoreCase(fixed) || ("true".equalsIgnoreCase(fixed)
                    && java.util.Arrays.equals(env.getActiveProfiles(), new String[]{"grey"})
                    && env.getProperty("CYF_LOCAL_QUEUE_ENABLED", Boolean.class, false));
        }
    }

    @Bean(destroyMethod = "close")
    @Conditional(RuntimeEnabled.class)
    public TaskSchedulingRuntime taskSchedulingRuntime(ScheduledWorkStore store, JobRegistry registry,
            RedissonClient redis, FixedTenantAdmissionPolicy scope, Environment environment) {
        // Deployment chooses capacity/recovery settings explicitly, rather than inheriting an arbitrary library limit.
        String prefix = "cyf.task.scheduling.";
        if (environment.getProperty("cyf.security.fixed-tenant.enabled", Boolean.class, false)
                && (scope.clientId() == null || environment.getRequiredProperty(prefix + "node-id").isBlank())) {
            throw new IllegalStateException("Grey workers require a fixed client and node ID");
        }
        return new TaskSchedulingRuntime(store, registry, redis, scope,
                environment.getRequiredProperty(prefix + "node-id"),
                environment.getRequiredProperty(prefix + "workers", Integer.class),
                environment.getRequiredProperty(prefix + "control-workers", Integer.class),
                environment.getRequiredProperty(prefix + "batch-size", Integer.class),
                environment.getRequiredProperty(prefix + "lease-ms", Long.class),
                environment.getRequiredProperty(prefix + "retry-ms", Long.class),
                environment.getRequiredProperty(prefix + "recovery-ms", Long.class),
                environment.getRequiredProperty(prefix + "owner-retry-ms", Long.class));
    }
}
