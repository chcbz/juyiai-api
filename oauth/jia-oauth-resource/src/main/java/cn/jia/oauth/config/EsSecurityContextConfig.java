package cn.jia.oauth.config;

import cn.jia.oauth.filter.EsSecurityContextFilter;
import cn.jia.oauth.filter.MinimalGreyTenantRouteFilter;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;

/**
 * 安全上下文配置类，用于配置和注册安全相关的过滤器
 *
 * @author chcbz
 * @since 2018年4月24日 上午11:57:33
 */
@Configuration(proxyBeanMethods = false)
public class EsSecurityContextConfig {
    /**
     * 创建并配置安全上下文过滤器的注册Bean
     * 该过滤器用于处理请求中的安全上下文信息
     *
     * @return 配置好的过滤器注册Bean
     */
    @Bean
    public FilterRegistrationBean<EsSecurityContextFilter> esSecurityContextFilter(
            FixedTenantAdmissionPolicy admission) {
        FilterRegistrationBean<EsSecurityContextFilter> filterRegistrationBean = new FilterRegistrationBean<>();
        filterRegistrationBean.setFilter(new EsSecurityContextFilter(
                admission));
        filterRegistrationBean.addUrlPatterns("/*");
        filterRegistrationBean.setOrder(2);
        return filterRegistrationBean;
    }
    @Bean
    public FilterRegistrationBean<MinimalGreyTenantRouteFilter> minimalGreyTenantRouteFilter(
            @Value("${cyf.security.fixed-tenant.enabled:false}") boolean enabled,
            @Value("${cyf.security.fixed-tenant.tenant-id:}") String tenantId,
            FixedTenantAdmissionPolicy admission, org.springframework.core.env.Environment env) {
        FilterRegistrationBean<MinimalGreyTenantRouteFilter> bean = new FilterRegistrationBean<>();
        var canaries = java.util.Set.<String>of();
        var policyAgents = java.util.Set.<String>of();
        if (enabled && env.matchesProfiles("grey & !prod & !production")
                && "true".equals(env.getProperty("cyf.team.native-isolated-enabled"))
                && "true".equals(env.getProperty("economy.team.isolated-enabled"))) {
            String ids = env.getProperty("cyf.team.grey-task-ids", "");
            if (!ids.isBlank()) canaries = java.util.Set.of(ids.split(",", -1));
            String agents = env.getProperty("cyf.team.grey-policy-agent-ids", "");
            if (!canaries.isEmpty() && !agents.isBlank()) policyAgents = java.util.Set.of(agents.split(",", -1));
        }
        boolean ordinary = enabled && env.matchesProfiles("grey & !prod & !production")
                && "true".equals(env.getProperty("cyf.grey.ordinary-tasks.enabled"));
        bean.setFilter(new MinimalGreyTenantRouteFilter(enabled, tenantId,
                env.matchesProfiles("grey") ? admission.clientId() : null, canaries, policyAgents,
                !policyAgents.isEmpty() && "true".equals(env.getProperty("cyf.team.supply.enabled")),
                ordinary, "true".equals(env.getProperty("cyf.grey.ordinary-tasks.quotes-enabled"))));
        bean.addUrlPatterns("/*");
        bean.setOrder(3);
        return bean;
    }

}
