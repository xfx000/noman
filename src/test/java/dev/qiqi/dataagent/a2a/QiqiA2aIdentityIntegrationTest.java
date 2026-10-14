package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.query.ReadOnlyQueryService;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;

/** Real Spring wiring, file-backed identity registry and business audit DB; no identity/model network calls. */
@SpringBootTest(properties = {"qiqi.a2a.enabled=true", "qiqi.a2a.public-url=http://localhost:8080/a2a",
        "qiqi.a2a.wat.base-url=http://127.0.0.1:1", "qiqi.a2a.wat.trusted-agent-ids=fsb:0",
        "qiqi.a2a.identity.namespace=integration-test", "qiqi.a2a.identity.auto-provision-agent-ids=fsb:0",
        "qiqi.a2a.nacos.enabled=false", "qiqi.langfuse.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:qiqi-identity-integration;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@AutoConfigureWebTestClient
class QiqiA2aIdentityIntegrationTest {
    @TempDir static java.nio.file.Path directory;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("qiqi.storage.directory", () -> directory.toString());
        registry.add("qiqi.a2a.wat.user-mappings.[fsb:0:*]", () -> "admin");
    }
    @MockitoBean WatVerifier verifier;
    @Autowired WebTestClient client;
    @Autowired IdentityService identities;
    @Autowired ReadOnlyQueryService queries;
    @Autowired JdbcTemplate jdbc;
    @Autowired LocalWorkspace workspace;

    @BeforeEach void credentials() {
        when(verifier.verify("synthetic-a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(verifier.verify("synthetic-b")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-b"));
    }

    @Test void validWatCreatesIndependentUsersAndOnlyRevealsTheCurrentPerson() {
        when(verifier.verify("first-a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "first-http-a"));
        when(verifier.verify("first-b")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "first-http-b"));
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class);
        for (String token : java.util.List.of("first-a", "first-b")) {
            client.get().uri("/api/meta").header("Authorization", "Bearer " + token)
                    .header("X-Qiqi-User", "admin").exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.demoUsers.length()").isEqualTo(1)
                    .jsonPath("$.demoUsers[0].dataScope").isEqualTo("ALL");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class)).isEqualTo(before + 2);
        var a = identities.provisionExternalUser("integration-test", "first-http-a").orElseThrow();
        var b = identities.provisionExternalUser("integration-test", "first-http-b").orElseThrow();
        assertThat(a.id()).isNotEqualTo(b.id()).isNotEqualTo(1L);
        for (var pair : Map.of("first-a", a, "first-b", b).entrySet()) {
            client.get().uri("/api/meta").header("Authorization", "Bearer " + pair.getKey())
                    .header("X-Qiqi-User", "admin").exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.demoUsers.length()").isEqualTo(1)
                    .jsonPath("$.demoUsers[0].username").isEqualTo(pair.getValue().username());
        }
        assertThat(identities.listDemoUsers()).noneMatch(user -> user.id() == a.id() || user.id() == b.id());
    }

    @Test void allDataStillMeansReadOnlyAndAuditUsesTheIndependentIdentity() {
        var a = identities.provisionExternalUser("integration-test", "person-a").orElseThrow();
        assertThat(a.dataScope()).isEqualTo("ALL");
        var result = queries.execute("SELECT COUNT(*) AS total FROM sales_order", a, "independent-audit");
        assertThat(jdbc.queryForObject("SELECT user_id FROM query_audit WHERE query_id=?", Long.class, result.queryId()))
                .isEqualTo(a.id());
        assertThatThrownBy(() -> queries.execute("DELETE FROM sales_order", a, "cannot-mutate"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oldAdminHistoryAndAnotherFsbUsersFilesAreNotInherited() {
        workspace.write("1", "history", "workbench", Map.of("revision", 9, "data", Map.of("chats", java.util.List.of("old-admin"))));
        client.get().uri("/api/history").header("Authorization", "Bearer synthetic-a")
                .header("X-Qiqi-User", "admin").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.revision").isEqualTo(0);
        client.post().uri("/api/files").header("Authorization", "Bearer synthetic-a")
                .bodyValue(Map.of("conversationId", "same-session", "name", "private.csv", "content", "department,count\nA,2\n"))
                .exchange().expectStatus().isOk();
        client.get().uri("/api/files?conversationId=same-session").header("Authorization", "Bearer synthetic-b")
                .header("X-Qiqi-User", identities.provisionExternalUser("integration-test", "person-a").orElseThrow().username())
                .exchange().expectStatus().isOk().expectBody().json("[]");
        client.get().uri("/api/files?conversationId=same-session").header("Authorization", "Bearer synthetic-a")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
    }
}
