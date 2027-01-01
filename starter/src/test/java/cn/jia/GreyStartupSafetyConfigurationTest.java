package cn.jia;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class GreyStartupSafetyConfigurationTest {
    private void start(Map<String, Object> overrides, String... profiles) throws IOException {
        try (var context = new AnnotationConfigApplicationContext()) {
            var env = context.getEnvironment();
            env.setActiveProfiles(profiles);
            var values = new HashMap<String, Object>();
            values.put("CYF_BUSINESS_TENANT_ID", "grey-test");
            values.put("CYF_BUSINESS_CLIENT_ID", "test-client");
            values.putAll(overrides);
            env.getPropertySources().addFirst(new ResourcePropertySource("classpath:application-grey.properties"));
            env.getPropertySources().addFirst(new MapPropertySource("test", values));
            context.register(GreyStartupSafetyConfiguration.class, FixedTenantStartupSafetyConfiguration.class);
            context.refresh();
            assertEquals(java.util.List.of(profiles).contains("grey"), context.containsBean("localGreySafety"));
        }
    }

    @Test void greyPackageStoresFollowTheirOwnLocalStateRoot() throws IOException {
        for(var entry:Map.of("grey","/tmp/juyiai-grey","minimal-grey","/tmp/cyf-gray-minimal").entrySet()) {
            var env=new org.springframework.mock.env.MockEnvironment();
            env.getPropertySources().addLast(new ResourcePropertySource("classpath:application-"+entry.getKey()+".properties"));
            String property="economy.skill.marketplace.package-store-root";
            assertEquals(entry.getValue()+"/skill-packages",env.getRequiredProperty(property));
            env.setProperty("CYF_LOCAL_STATE_ROOT","/private/fixture");
            assertEquals("/private/fixture/skill-packages",env.getRequiredProperty(property));
        }
    }

    @Test void localProfileBootsAndProductionDoesNotInstallGreyGuard() throws IOException {
        start(Map.of(), "grey");
        start(Map.of("cyf.security.fixed-tenant.enabled", "false", "CYF_BUSINESS_TENANT_ID", "0"), "prod");
    }

    @Test void onlyAllowsTheExistingReadOnlyPoolProbe() throws IOException {
        String prefix = "spring.datasource.hikari.";
        start(Map.of(prefix + "connection-test-query", "SELECT 1"), "grey");
        for (String key : new String[]{"catalog", "schema", "jdbc-url", "connection-init-sql", "connectionInitSql",
                "connection-test-query", "connectionTestQuery"}) {
            assertThrows(IllegalStateException.class, () -> start(Map.of(prefix + key, "unexpected"), "grey"), key);
        }
    }

    @Test void ordinaryQuotesRequireExactPreviewScopeWithoutIssuance() throws IOException {
        var values=new HashMap<String,Object>();
        values.put("cyf.grey.ordinary-tasks.enabled","true");
        start(values,"grey");
        values.put("cyf.grey.ordinary-tasks.quotes-enabled","true");
        assertThrows(IllegalStateException.class,()->start(values,"grey"));
        values.put("economy.preview.enabled","true");
        values.put("economy.preview.allowed-scopes[0].tenant-id","grey-test");
        values.put("economy.preview.allowed-scopes[0].client-id","other");
        assertThrows(IllegalStateException.class,()->start(values,"grey"));
        values.put("economy.preview.allowed-scopes[0].client-id","test-client");
        start(values,"grey");
        values.put("economy.preview.test-issuance-enabled","true");
        assertThrows(IllegalStateException.class,()->start(values,"grey"));
    }

    @Test void rejectsExternalEmbeddingOrSharedSearchBeforeStartingWorkers() {
        for (var override : Map.of("spring.ai.model.embedding", "openai",
                "spring.elasticsearch.uris", "http://127.0.0.1:9200",
                "spring.elasticsearch.uris[0]", "https://remote.invalid").entrySet()) {
            assertThrows(IllegalStateException.class, () -> start(Map.of(override.getKey(), override.getValue()), "grey"),
                    override.getKey());
        }
    }

    @Test void rejectsUnsafeOverridesBeforeStartingWorkers() {
        assertThrows(IllegalStateException.class, () -> start(Map.of(), "prod", "grey"));
        for (var override : Map.of("CYF_BUSINESS_TENANT_ID", "0", "CYF_BUSINESS_CLIENT_ID", " ",
                "cyf.security.fixed-tenant.enabled", "false", "spring.datasource.url", "jdbc:mysql://remote/prod",
                "spring.data.redis.host", "remote", "spring.data.redis.port", "6379", "server.address", "0.0.0.0", "spring.sql.init.mode", "always",
                "cyf.security.oauth.issuer-client-ids", "other").entrySet()) {
            assertThrows(RuntimeException.class, () -> start(Map.of(override.getKey(), override.getValue()), "grey"),
                    override.getKey());
        }
    }
}
