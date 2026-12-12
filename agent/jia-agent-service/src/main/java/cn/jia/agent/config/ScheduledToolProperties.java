package cn.jia.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.List;

/** Opt-in per persona and immutable published task revision. Empty config exposes no tools. */
@ConfigurationProperties(prefix="jia.agent.scheduled-tools")
public record ScheduledToolProperties(List<Binding> bindings) {
    public ScheduledToolProperties {
        bindings = bindings == null ? List.of() : List.copyOf(bindings);
    }
    public record Binding(String persona, String code, String publicationSha) { }
}
