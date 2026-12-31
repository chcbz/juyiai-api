package cn.jia;

import cn.jia.core.security.TenantClaimPolicy;
import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.config.EconomyPreviewProperties;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import java.util.List;

/** Reject accidental production overrides before creating pools or starting workers. */
@Configuration(proxyBeanMethods = false)
@Profile("grey")
class GreyStartupSafetyConfiguration {
    @Bean
    static BeanFactoryPostProcessor localGreySafety(Environment env) {
        return factory -> {
            String tenant = TenantClaimPolicy.exact(env.getRequiredProperty("cyf.security.fixed-tenant.tenant-id"));
            String client = TenantClaimPolicy.exact(env.getRequiredProperty("cyf.security.fixed-tenant.client-id"));
            if (env.getActiveProfiles().length != 1 || !env.getProperty("cyf.security.fixed-tenant.enabled", Boolean.class, false)
                    || "0".equals(tenant) || !client.equals(env.getRequiredProperty("cyf.security.oauth.issuer-client-ids"))
                    || client.contains(",")) {
                throw new IllegalStateException("Grey requires one non-production tenant, client and profile");
            }
            Binder settings = Binder.get(env);
            if ("true".equals(env.getProperty("cyf.grey.ordinary-tasks.quotes-enabled"))) {
                var preview = new EconomyPreviewGate(settings.bind("economy.preview", EconomyPreviewProperties.class).get());
                if (!preview.allows(tenant, client) || preview.testIssuanceEnabled()) {
                    throw new IllegalStateException("Grey quotes require the admitted preview scope without currency issuance");
                }
            }
            if (!"none".equals(env.getProperty("spring.ai.model.embedding"))
                    || !List.of("http://127.0.0.1:19200").equals(settings.bind("spring.elasticsearch.uris",
                            Bindable.listOf(String.class)).orElse(List.of()))) {
                throw new IllegalStateException("Grey requires local capability search and disabled embedding transport");
            }
            if (!"127.0.0.1".equals(env.getProperty("server.address"))
                    || !"127.0.0.1".equals(env.getProperty("spring.data.redis.host"))
                    || !"16479".equals(env.getProperty("spring.data.redis.port"))
                    || env.containsProperty("spring.data.redis.url")
                    || env.containsProperty("spring.data.redis.cluster.nodes")
                    || env.containsProperty("spring.data.redis.sentinel.master")
                    || env.containsProperty("spring.redis.redisson.file")
                    || env.containsProperty("spring.redis.redisson.config")
                    || !"jdbc:mysql://127.0.0.1:13306/juyiai_grey?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
                            .equals(env.getProperty("spring.datasource.url"))
                    || settings.bind("spring.datasource.hikari.jdbc-url", String.class).isBound()
                    || settings.bind("spring.datasource.hikari.catalog", String.class).isBound()
                    || settings.bind("spring.datasource.hikari.schema", String.class).isBound()
                    || settings.bind("spring.datasource.hikari.connection-init-sql", String.class).isBound()
                    || !"SELECT 1".equalsIgnoreCase(settings.bind("spring.datasource.hikari.connection-test-query",
                            String.class).orElse("SELECT 1"))
                    || env.containsProperty("spring.datasource.jndi-name")
                    || !"never".equals(env.getProperty("spring.sql.init.mode"))
                    || !"none".equals(env.getProperty("spring.jpa.hibernate.ddl-auto"))) {
                throw new IllegalStateException("Grey requires isolated local resources and disabled schema initialization");
            }
        };
    }
}
