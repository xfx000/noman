package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.*;
import dev.qiqi.dataagent.agent.CreativeFeature;
import dev.qiqi.dataagent.agent.DataAgentService;
import dev.qiqi.dataagent.agent.RunCoordinator;
import dev.qiqi.dataagent.chart.ChartProperties;
import dev.qiqi.dataagent.network.WebSearchProperties;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.plan.AnalysisPlanGate;
import dev.qiqi.dataagent.web.AgentEventMapper;
import dev.qiqi.dataagent.web.ApiExceptionHandler;
import dev.qiqi.dataagent.web.ChatController;
import io.agentscope.core.a2a.server.auth.*;
import java.net.URI;
import java.time.Duration;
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

    private IdentityService delegatedIdentities() {
        var identities = mock(IdentityService.class);
        for (var user : List.of(new UserIdentity(101, "fsb_test_one", "FSB Test One", "ALL", null),
                new UserIdentity(102, "fsb_test_two", "FSB Test Two", "ALL", null))) {
            when(identities.findActiveById(Long.toString(user.id()))).thenReturn(Optional.of(user));
            when(identities.findActiveByUsername(user.username())).thenReturn(Optional.of(user));
        }
        return identities;
    }

    private WebTestClient nativeClient(IdentityService identities, RunTraceStore traces) {
        A2aAuthResolver auth = request -> {
            String userId = switch (request.getBearerToken().orElse("")) {
                case "verified-first" -> "101";
                case "verified-second" -> "102";
                case "verified-unprovisioned" -> "103";
                default -> throw new A2aAuthException(401, "WAT_REQUIRED");
            };
            return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), userId);
        };
        var controller = new ChatController(mock(DataAgentService.class), mock(CreativeFeature.class), identities,
                mock(AgentEventMapper.class), new ChartProperties(false, URI.create("http://localhost:3033/mcp"), Duration.ofSeconds(30)),
                new WebSearchProperties(false, "", Duration.ofSeconds(15)), traces, mock(RunCoordinator.class),
                mock(AnalysisPlanGate.class), Duration.ofMinutes(10), true);
        return WebTestClient.bindToController(controller).controllerAdvice(new ApiExceptionHandler())
                .webFilter(new QiqiA2aApiSecurityFilter(auth, identities)).build();
    }

    @Test void metadataCannotBeReadUsingOnlyAForgedDemoHeader() {
        var identities = delegatedIdentities();
        nativeClient(identities, new RunTraceStore()).get().uri("/api/meta")
                .header("X-Qiqi-User", "admin").exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(identities);
    }

    @Test void metadataUsesVerifiedIdentityEvenWhenMultipleImpersonationHeadersAreSupplied() {
        var identities = delegatedIdentities();
        nativeClient(identities, new RunTraceStore()).get().uri("/api/meta")
                .header("Authorization", "Bearer verified-first")
                .header("X-Qiqi-User", "admin", "fsb_test_two")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.currentUser.username").isEqualTo("fsb_test_one")
                .jsonPath("$.demoUsers.length()").isEqualTo(1)
                .jsonPath("$.demoUsers[0].username").isEqualTo("fsb_test_one")
                .jsonPath("$.demoUserSelectionEnabled").isEqualTo(false);
        verify(identities).findActiveById("101");
        verify(identities).findActiveByUsername("fsb_test_one");
        verifyNoMoreInteractions(identities);
    }

    @Test void metadataDoesNotReuseAnotherDelegatedUsersIdentity() {
        var identities = delegatedIdentities();
        var client = nativeClient(identities, new RunTraceStore());
        for (var entry : Map.of("verified-first", "fsb_test_one", "verified-second", "fsb_test_two").entrySet()) {
            client.get().uri("/api/meta").header("Authorization", "Bearer " + entry.getKey())
                    .header("X-Qiqi-User", "admin").exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.currentUser.username").isEqualTo(entry.getValue())
                    .jsonPath("$.demoUsers.length()").isEqualTo(1)
                    .jsonPath("$.demoUsers[0].username").isEqualTo(entry.getValue());
        }
        verify(identities, never()).listDemoUsers();
    }

    @Test void verifiedButUnprovisionedUserCannotFallbackToForgedAdmin() {
        var identities = delegatedIdentities();
        nativeClient(identities, new RunTraceStore()).get().uri("/api/meta")
                .header("Authorization", "Bearer verified-unprovisioned").header("X-Qiqi-User", "admin")
                .exchange().expectStatus().isForbidden();
        verify(identities).findActiveById("103");
        verifyNoMoreInteractions(identities);
    }

    @Test void forgedHeaderCannotReadAnotherDelegatedUsersNativeRunOrExecution() {
        var identities = delegatedIdentities();
        var traces = new RunTraceStore();
        var run = traces.start(102, "synthetic-conversation", false);
        run.fail("AGENT_FAILED");
        var client = nativeClient(identities, traces);
        for (String suffix : List.of("", "/execution")) {
            client.get().uri("/api/runs/" + run.id() + suffix)
                    .header("Authorization", "Bearer verified-first").header("X-Qiqi-User", "fsb_test_two")
                    .exchange().expectStatus().isNotFound();
            client.get().uri("/api/runs/" + run.id() + suffix)
                    .header("Authorization", "Bearer verified-second").header("X-Qiqi-User", "admin")
                    .exchange().expectStatus().isOk();
        }
    }
}
