package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.server.auth.A2aAuthException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

final class IdentityServiceWatVerifier implements WatVerifier {
    private static final String PATH = "/tokens/wat/info";
    private final QiqiA2aProperties.Wat config;
    private final QiqiA2aProperties.Nacos agentIdentity;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    IdentityServiceWatVerifier(QiqiA2aProperties.Wat config, QiqiA2aProperties.Nacos agentIdentity, ObjectMapper json) {
        this.config = config; this.agentIdentity = agentIdentity; this.json = json;
    }

    @Override public VerifiedIdentity verify(String token) {
        if (config.baseUrl().isBlank()) throw error(503, "WAT_NOT_CONFIGURED");
        try {
            String body = json.writeValueAsString(Map.of("wat", token));
            var request = HttpRequest.newBuilder(URI.create(config.baseUrl() + PATH))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (hasText(agentIdentity.identityId()) || hasText(agentIdentity.identitySecret())) {
                if (!hasText(agentIdentity.identityId()) || !hasText(agentIdentity.identitySecret()))
                    throw error(503, "WAT_NOT_CONFIGURED");
                request.header("Authorization", "Secret " + base64Url(agentIdentity.identityId())
                        + "." + base64Url(agentIdentity.identitySecret()));
            } else if (hasText(config.platformId()) && hasText(config.platformKey())) {
                Mac hmac = Mac.getInstance("HmacSHA256");
                hmac.init(new SecretKeySpec(config.platformKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                String signature = HexFormat.of().formatHex(hmac.doFinal((PATH + body).getBytes(StandardCharsets.UTF_8)));
                request.header("Authorization", config.platformId() + ":" + signature);
            } else throw error(503, "WAT_NOT_CONFIGURED");
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 500) throw error(503, "WAT_SERVICE_UNAVAILABLE");
            if (response.statusCode() != 200) throw error(401, "WAT_INVALID");
            var payload = json.readTree(response.body());
            if (!payload.path("code").isIntegralNumber() || payload.path("code").asInt() != 0)
                throw error(401, "WAT_INVALID");
            var data = payload.path("data");
            String agent = data.path("agentId").asText("");
            String user = data.path("userId").asText("");
            if (agent.isBlank() || user.isBlank()) throw error(401, "WAT_IDENTITY_MISSING");
            return new VerifiedIdentity(agent, user);
        } catch (A2aAuthException error) { throw error; }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw error(503, "WAT_SERVICE_UNAVAILABLE"); }
        catch (Exception error) { throw error(503, "WAT_SERVICE_UNAVAILABLE"); }
    }

    private static A2aAuthException error(int status, String code) {
        return new A2aAuthException(status, code, "身份认证未通过或身份服务暂不可用");
    }

    private static String base64Url(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasText(String value) { return value != null && !value.isBlank(); }
}
