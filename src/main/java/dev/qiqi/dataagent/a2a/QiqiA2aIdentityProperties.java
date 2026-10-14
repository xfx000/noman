package dev.qiqi.dataagent.a2a;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Server-owned provisioning policy; never read from A2A message metadata. */
@ConfigurationProperties("qiqi.a2a.identity")
public record QiqiA2aIdentityProperties(
        @DefaultValue("fsb:0") Set<String> autoProvisionAgentIds, String namespace) {
    public QiqiA2aIdentityProperties {
        autoProvisionAgentIds = autoProvisionAgentIds == null ? Set.of("fsb:0") : Set.copyOf(autoProvisionAgentIds);
        namespace = namespace == null ? "" : namespace.trim();
        if (namespace.length() > 512) throw new IllegalArgumentException("Identity namespace is too long");
    }

    String effectiveNamespace(String watBaseUrl) {
        if (!namespace.isBlank()) return namespace;
        URI uri = URI.create(watBaseUrl.trim()).normalize();
        if (uri.getHost() == null || !Set.of("http", "https").contains(uri.getScheme())
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("A trusted WAT base URL or explicit identity namespace is required");
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        String authority = uri.getHost().toLowerCase(Locale.ROOT)
                + (port < 0 || (port == 80 && scheme.equals("http")) || (port == 443 && scheme.equals("https"))
                ? "" : ":" + port);
        // Keep encoded path separators distinct: they may address different identity tenants.
        return "wat:" + scheme + "://" + authority + uri.getRawPath().replaceAll("/+$", "");
    }
}
