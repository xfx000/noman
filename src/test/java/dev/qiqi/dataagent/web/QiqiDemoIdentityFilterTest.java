package dev.qiqi.dataagent.web;

import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import static org.mockito.Mockito.*;

class QiqiDemoIdentityFilterTest {
    @RestController static class Resource {
        @GetMapping("/api/resource") String data(@RequestHeader("X-Qiqi-User") String user) { return user; }
        @GetMapping({"/api/meta", "/api/settings", "/outside"}) String publicResource() { return "public"; }
    }
    private IdentityService identities() {
        var identities = mock(IdentityService.class);
        when(identities.listDemoUsers()).thenReturn(List.of(
                new UserIdentity(1, "admin", "Admin", "ALL", null),
                new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L),
                new UserIdentity(3, "bob", "Bob", "DEPARTMENT", 20L)));
        return identities;
    }
    private WebTestClient client(IdentityService identities) {
        return WebTestClient.bindToController(new Resource())
                .webFilter(new QiqiDemoIdentityFilter(identities)).build();
    }
    @Test void fixedDemoUsersStillWork() {
        var client = client(identities());
        for (String username : List.of("admin", "alice", "bob"))
            client.get().uri("/api/resource").header("X-Qiqi-User", username)
                    .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo(username);
    }
    @Test void persistedExternalAndOtherInternalUsernamesCannotBeImpersonated() {
        var identities = identities();
        when(identities.findActiveByUsername("ext_existing"))
                .thenReturn(Optional.of(new UserIdentity(1000000001L, "ext_existing", "External", "ALL", null)));
        var client = client(identities);
        for (String username : List.of("ext_existing", "internal_account", "1000000001", "admin,alice"))
            client.get().uri("/api/resource").header("X-Qiqi-User", username).exchange().expectStatus().isForbidden();
        verify(identities, never()).findActiveByUsername(anyString());
    }
    @Test void noHeaderPreservesPublicMetaAndSettingsBehavior() {
        var identities = identities();
        var client = client(identities);
        for (String path : List.of("/api/meta", "/api/settings"))
            client.get().uri(path).exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("public");
        verifyNoInteractions(identities);
    }
    @Test void missingHeaderStillReachesExistingControllerValidation() {
        var identities = identities();
        client(identities).get().uri("/api/resource").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(identities);
    }
    @Test void duplicateHeadersAreRejectedEvenWhenBothValuesAreDemoUsers() {
        var identities = identities();
        client(identities).get().uri("/api/resource").header("X-Qiqi-User", "admin", "alice")
                .exchange().expectStatus().isForbidden();
        client(identities).get().uri("/api/resource").header("X-Qiqi-User", "admin", "admin")
                .exchange().expectStatus().isForbidden();
        verifyNoInteractions(identities);
    }
    @Test void emptyIdentityHeaderIsRejected() {
        var identities = identities();
        client(identities).get().uri("/api/resource").header("X-Qiqi-User", "")
                .exchange().expectStatus().isForbidden();
        verifyNoInteractions(identities);
    }
    @Test void filterDoesNotAffectNonApiRoutes() {
        var identities = identities();
        client(identities).get().uri("/outside").header("X-Qiqi-User", "ext_existing")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("public");
        verifyNoInteractions(identities);
    }
}
