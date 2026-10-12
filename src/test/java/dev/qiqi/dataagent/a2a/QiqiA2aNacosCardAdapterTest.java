package dev.qiqi.dataagent.a2a;

import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import com.alibaba.nacos.api.ai.model.a2a.SecurityScheme;
import com.alibaba.nacos.api.exception.NacosException;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QiqiA2aNacosCardAdapterTest {
    @Test void copiesThePublicationAndLeavesOtherSchemesAndMetadataUnchanged() throws Exception {
        AiService service = mock(AiService.class);
        AgentCard source = new AgentCard();
        source.setName("qiqi-test");
        var wat = new SecurityScheme();
        wat.putAll(Map.of("scheme", "bearer", "bearerFormat", "WAT"));
        var other = new SecurityScheme();
        other.putAll(Map.of("type", "apiKey", "name", "X-Key", "in", "header"));
        source.setSecuritySchemes(Map.of("wat", wat, "other", other));
        QiqiA2aNacosCardAdapter.wrap(service).releaseAgentCard(source, "SERVICE", false);
        ArgumentCaptor<AgentCard> card = ArgumentCaptor.forClass(AgentCard.class);
        verify(service).releaseAgentCard(card.capture(), eq("SERVICE"), eq(false));
        assertThat(card.getValue()).isNotSameAs(source);
        assertThat(wat).doesNotContainKey("type");
        assertThat(card.getValue().getSecuritySchemes().get("wat")).containsEntry("type", "http");
        assertThat(card.getValue().getSecuritySchemes().get("other")).isEqualTo(other);
    }
    @Test void preservesExistingTypesAndDoesNotInferUnknownSchemes() throws Exception {
        for (Map<String, Object> scheme : List.<Map<String, Object>>of(
                Map.of("type", "http", "scheme", "bearer", "bearerFormat", "WAT"),
                Map.of("scheme", "basic"), Map.of("scheme", "bearer", "bearerFormat", "OTHER"))) {
            AiService service = mock(AiService.class);
            AgentCard source = new AgentCard();
            var wat = new SecurityScheme();
            wat.putAll(scheme);
            source.setSecuritySchemes(Map.of("wat", wat));
            QiqiA2aNacosCardAdapter.wrap(service).releaseAgentCard(source, "SERVICE", true);
            ArgumentCaptor<AgentCard> card = ArgumentCaptor.forClass(AgentCard.class);
            verify(service).releaseAgentCard(card.capture(), eq("SERVICE"), eq(true));
            assertThat(card.getValue().getSecuritySchemes().get("wat")).isEqualTo(wat);
        }
    }
    @Test void delegatesLifecycleAndUnwrapsNacosErrorsWithoutChangingTheirType() throws Exception {
        AiService service = mock(AiService.class);
        var error = new NacosException(403, "denied");
        doThrow(error).when(service).releaseAgentCard(any(AgentCard.class), eq("SERVICE"), eq(true));
        var adapter = QiqiA2aNacosCardAdapter.wrap(service);
        assertThatThrownBy(() -> adapter.releaseAgentCard(new AgentCard(), "SERVICE", true)).isSameAs(error);
        adapter.shutdown();
        verify(service).shutdown();
    }
    @Test void registryPublishesTypedWatWithoutChangingSourceCardOrEndpointLifecycle() throws Exception {
        AiService service = mock(AiService.class);
        var source = org.a2aproject.sdk.spec.AgentCard.builder().name("qiqi-test").version("1").description("Test")
                .capabilities(org.a2aproject.sdk.spec.AgentCapabilities.builder().streaming(true).build()).skills(List.of())
                .supportedInterfaces(List.of(new org.a2aproject.sdk.spec.AgentInterface("JSONRPC", "http://localhost:8080/a2a")))
                .url("http://localhost:8080/a2a").preferredTransport("JSONRPC")
                .securitySchemes(Map.of("wat", org.a2aproject.sdk.spec.HTTPAuthSecurityScheme.builder()
                        .scheme("bearer").bearerFormat("WAT").build()))
                .defaultInputModes(List.of("text/plain")).defaultOutputModes(List.of("text/plain")).build();
        var transport = io.agentscope.core.a2a.server.transport.TransportProperties.builder("JSONRPC")
                .host("localhost").port(8080).path("/a2a").build();
        new QiqiA2aRegistryConfiguration().qiqiAgentRegistry(service).register(source, List.of(transport));
        ArgumentCaptor<AgentCard> card = ArgumentCaptor.forClass(AgentCard.class);
        verify(service).releaseAgentCard(card.capture(), eq("SERVICE"), eq(true));
        assertThat(card.getValue().getSecuritySchemes().get("wat"))
                .containsEntry("type", "http").containsEntry("scheme", "bearer").containsEntry("bearerFormat", "WAT");
        assertThat(card.getValue().getUrl()).isEqualTo("http://localhost:8080/a2a");
        verify(service).registerAgentEndpoint(eq("qiqi-test"), any(AgentEndpoint.class));
        assertThat(source.securitySchemes().get("wat"))
                .isInstanceOf(org.a2aproject.sdk.spec.HTTPAuthSecurityScheme.class);
    }
}
