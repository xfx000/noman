package dev.qiqi.dataagent.a2a;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.Map;
import java.util.Set;

@ConfigurationProperties("qiqi.a2a")
public record QiqiA2aProperties(boolean enabled, String name, String publicUrl, Wat wat, Nacos nacos) {
    public QiqiA2aProperties {
        name = name == null || name.isBlank() ? "qiqi-data-agent" : name.trim();
        publicUrl = publicUrl == null ? "" : publicUrl.trim();
        wat = wat == null ? new Wat("", "", "", Set.of(), Map.of()) : wat;
        nacos = nacos == null ? new Nacos(false, "", "", "") : nacos;
    }
    public record Wat(String baseUrl, String platformId, String platformKey,
                      Set<String> trustedAgentIds, Map<String, String> userMappings) {
        public Wat {
            baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
            platformId = platformId == null ? "" : platformId;
            platformKey = platformKey == null ? "" : platformKey;
            trustedAgentIds = trustedAgentIds == null ? Set.of() : Set.copyOf(trustedAgentIds);
            userMappings = userMappings == null ? Map.of() : Map.copyOf(userMappings);
        }
        @Override public String toString() { return "Wat[credentials=REDACTED]"; }
    }
    public record Nacos(boolean enabled, String serverAddr, String identityId, String identitySecret) {
        @Override public String toString() { return "Nacos[enabled=" + enabled + ", credentials=REDACTED]"; }
    }
}
