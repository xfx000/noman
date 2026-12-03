package dev.qiqi.dataagent.a2a;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(properties = {"qiqi.a2a.enabled=true", "qiqi.a2a.public-url=http://localhost:8080/a2a",
        "qiqi.a2a.wat.base-url=http://127.0.0.1:1", "qiqi.a2a.wat.trusted-agent-ids=fsb-test"})
@AutoConfigureWebTestClient
class QiqiA2aApplicationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void wildcardMapping(org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("qiqi.a2a.wat.user-mappings.[fsb:0:*]", () -> "admin");
    }
    @Autowired WebTestClient client;
    @Autowired io.agentscope.core.a2a.server.AgentScopeA2aServer server;
    @Autowired QiqiA2aProperties a2aProperties;
    @Test void bindsPunctuationInExplicitCallerWildcard() {
        org.assertj.core.api.Assertions.assertThat(a2aProperties.wat().userMappings()).containsEntry("fsb:0:*", "admin");
    }
    @Test void exportWireFixturesForCrossLanguageContractVerification() throws Exception {
        var body = client.get().uri("/.well-known/agent-card.json").exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/a2a-card-wire.json"), body);
        var nacos = io.agentscope.core.nacos.a2a.utils.AgentCardConverterUtil.convertToNacosAgentCard(server.getAgentCard());
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/a2a-card-nacos-sdk.json"),
                com.alibaba.nacos.common.utils.JacksonUtils.toJson(nacos));
        // Capture the actual SDK registration path; never connect to a Registry in a test.
        var service = org.mockito.Mockito.mock(com.alibaba.nacos.api.ai.AiService.class);
        new QiqiA2aRegistryConfiguration().qiqiAgentRegistry(service).register(server.getAgentCard(), java.util.List.of(
                io.agentscope.core.a2a.server.transport.TransportProperties.builder("JSONRPC")
                        .host("localhost").port(8080).path("/a2a").build()));
        var published = org.mockito.ArgumentCaptor.forClass(com.alibaba.nacos.api.ai.model.a2a.AgentCard.class);
        org.mockito.Mockito.verify(service).releaseAgentCard(published.capture(), org.mockito.ArgumentMatchers.eq("SERVICE"), org.mockito.ArgumentMatchers.eq(true));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/a2a-card-nacos.json"),
                com.alibaba.nacos.common.utils.JacksonUtils.toJson(published.getValue()));
    }
    @Test void actualApplicationStartsAndPublishesProtectedCard() {
        client.get().uri("/.well-known/agent-card.json").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.name").isEqualTo("qiqi-data-agent")
                .jsonPath("$.supportedInterfaces[0].protocolVersion").isEqualTo("1.0")
                .jsonPath("$.defaultOutputModes[3]").isEqualTo("application/a2ui+json")
                .jsonPath("$.securitySchemes.wat.httpAuthSecurityScheme.scheme").isEqualTo("bearer");
    }
    @Test void actualApplicationRejectsDemoHeaderWhenA2aIsEnabled() {
        client.get().uri("/api/meta").header("X-Qiqi-User", "admin").exchange().expectStatus().isUnauthorized();
    }
}
