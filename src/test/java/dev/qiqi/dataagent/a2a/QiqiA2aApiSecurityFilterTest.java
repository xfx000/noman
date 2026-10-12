package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.*;
import io.agentscope.core.a2a.server.auth.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.*;
import static org.mockito.Mockito.*;

class QiqiA2aApiSecurityFilterTest {
    @RestController static class Resource {
        @GetMapping("/api/evidence/test") String data(@RequestHeader("X-Qiqi-User") String user) { return user; }
    }
    private WebTestClient client() {
        var identities = mock(IdentityService.class);
        when(identities.findActiveById("2")).thenReturn(Optional.of(new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L)));
        A2aAuthResolver auth = request -> {
            if (!request.getBearerToken().orElse("").equals("verified-wat")) throw new A2aAuthException(401, "WAT_REQUIRED");
            return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), "2");
        };
        return WebTestClient.bindToController(new Resource()).webFilter(new QiqiA2aApiSecurityFilter(auth, identities)).build();
    }
    @Test void demoHeaderAloneCannotReadResources() {
        client().get().uri("/api/evidence/test").header("X-Qiqi-User", "admin").exchange().expectStatus().isUnauthorized();
    }
    @Test void demoHeaderCannotOverrideVerifiedUser() {
        client().get().uri("/api/evidence/test").header("X-Qiqi-User", "admin").header("Authorization", "Bearer verified-wat")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("alice");
    }
    @Test void a2aCallerCannotConfigureGlobalSettings() {
        client().post().uri("/api/settings/model").header("Authorization", "Bearer verified-wat").exchange().expectStatus().isForbidden();
    }
}
