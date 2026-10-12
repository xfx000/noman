package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.a2a.server.auth.A2aAuthException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class IdentityServiceWatVerifierTest {
    @Test void agentSecretAuthenticatesWatLookupEvenWhenNacosRegistrationIsOff() throws Exception {
        var authorization = new AtomicReference<String>();
        var requestBody = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/tokens/wat/info", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"code\":0,\"data\":{\"agentId\":\"fsb:0\",\"userId\":\"alice-domain\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            var wat = new QiqiA2aProperties.Wat("http://127.0.0.1:" + server.getAddress().getPort(),
                    "fsb", "unrelated-platform-key", Set.of("fsb:0"), Map.of());
            var identity = new QiqiA2aProperties.Nacos(false, "", "registry:qiqi-assistant", "demo|secret+value");
            var verified = new IdentityServiceWatVerifier(wat, identity, new ObjectMapper()).verify("test-wat");
            assertThat(verified).isEqualTo(new WatVerifier.VerifiedIdentity("fsb:0", "alice-domain"));
            assertThat(new ObjectMapper().readTree(requestBody.get()).path("wat").asText()).isEqualTo("test-wat");
            assertThat(authorization.get()).isEqualTo("Secret " + encoded(identity.identityId())
                    + "." + encoded(identity.identitySecret()));
            assertThat(authorization.get()).doesNotContain("=");
        } finally {
            server.stop(0);
        }
    }

    @Test void missingHalfOfAgentCredentialFailsClosed() {
        var wat = new QiqiA2aProperties.Wat("http://127.0.0.1:1", "", "", Set.of("fsb:0"), Map.of());
        var identity = new QiqiA2aProperties.Nacos(false, "", "registry:qiqi-assistant", "");
        assertThatThrownBy(() -> new IdentityServiceWatVerifier(wat, identity, new ObjectMapper()).verify("test-wat"))
                .isInstanceOfSatisfying(A2aAuthException.class, error -> {
                    assertThat(error.getHttpStatus()).isEqualTo(503);
                    assertThat(error.getCode()).isEqualTo("WAT_NOT_CONFIGURED");
                });
    }

    private static String encoded(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
