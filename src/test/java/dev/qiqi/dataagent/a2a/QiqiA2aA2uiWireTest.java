package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import dev.qiqi.dataagent.chart.ChartArtifactStore;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import dev.qiqi.dataagent.storage.StorageProperties;
import dev.qiqi.dataagent.web.AgentEventMapper;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.auth.*;
import io.agentscope.core.a2a.server.card.ConfigurableAgentCard;
import io.agentscope.core.a2a.server.executor.runner.*;
import io.agentscope.core.a2a.server.transport.TransportProperties;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

/** Real company SDK + synthetic stored evidence; no model, business database, Registry or WAT service. */
class QiqiA2aA2uiWireTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> task = new AtomicReference<>();

    private WebTestClient client(ChartArtifact artifact, boolean filesEnabled) {
        var charts = new ChartArtifactStore(new LocalWorkspace(new StorageProperties(directory), json));
        charts.save("2", artifact);
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "chart-contract"; }
            public String getAgentDescription() { return "Synthetic A2UI chart contract"; }
            public void stop(String id) {}
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                task.set(options.getTaskId());
                var projection = new QiqiA2aEventProjection(charts, "2");
                var trace = new RunTraceStore().start(2, "a2ui-synthetic", false);
                var end = new ToolResultEndEvent("r", "chart", "generate_chart", ToolResultState.SUCCESS);
                end.withMetadata(Map.of("chart", artifact));
                return Flux.fromIterable(List.of(new ToolResultStartEvent("r", "chart", "generate_chart"), end,
                        new AgentResultEvent(new AssistantMessage("合成数据分析完成。")))).concatMap(raw -> {
                    trace.accept(new AgentEventMapper(json).map(raw));
                    return Flux.fromIterable(projection.events(raw, trace));
                });
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("chart-contract").url("http://localhost/a2a")
                        .version("1").defaultOutputModes(List.of("text/markdown", QiqiA2aA2uiBridge.MEDIA_TYPE)).build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> {
                    String token = request.getBearerToken().orElse("");
                    if (!Set.of("test-owner", "test-other").contains(token)) throw new A2aAuthException(401, "WAT_INVALID");
                    return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), token.equals("test-owner") ? "2" : "3");
                }).build();
        return WebTestClient.bindToController(new QiqiA2aController(server, filesEnabled)).configureClient()
                .responseTimeout(Duration.ofSeconds(10)).build();
    }
    private String request(String method) throws Exception {
        return json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "chart-test", "method", method,
                "params", Map.of("message", Map.of("messageId", "chart-question", "contextId", "fsb-session",
                        "role", "ROLE_USER", "parts", List.of(Map.of("text", "展示合成图表"))))));
    }
    private List<JsonNode> stream(WebTestClient client) throws Exception {
        return client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer test-owner")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendStreamingMessage"))
                .exchange().expectStatus().isOk().returnResult(String.class).getResponseBody()
                .takeUntil(frame -> frame.contains("TASK_STATE_COMPLETED") || frame.contains("TASK_STATE_FAILED"))
                .map(this::read).collectList().block(Duration.ofSeconds(10));
    }
    private JsonNode getTask(WebTestClient client, String token) throws Exception {
        String request = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "chart-history", "method", "GetTask", "params", Map.of("id", task.get())));
        return read(client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody());
    }
    private JsonNode read(String value) {
        try { return json.readTree(value); }
        catch (Exception error) { throw new AssertionError("Invalid SDK JSON", error); }
    }
    private List<JsonNode> uiParts(JsonNode root) {
        var parts = new ArrayList<JsonNode>();
        collect(root, parts);
        return parts;
    }
    private void collect(JsonNode node, List<JsonNode> parts) {
        if (node.path("mediaType").asText().equals(QiqiA2aA2uiBridge.MEDIA_TYPE) && node.has("data")) parts.add(node);
        else if (node.isContainerNode()) node.forEach(child -> collect(child, parts));
    }
    private ChartArtifact chart(String type) {
        return QiqiA2aChartMarkdownTest.chart(type, List.of(Map.of("department", "研发部", "orders", 120),
                Map.of("department", "产品部", "orders", 80)), null);
    }

    @ParameterizedTest @ValueSource(strings = {"bar", "horizontal_bar", "line", "pie"})
    void realSdkStreamAndGetTaskPreserveTypedChartsAndReportFiles(String type) throws Exception {
        var artifact = chart(type);
        var client = client(artifact, true);
        var frames = stream(client);
        var finalUpdate = frames.stream().map(frame -> frame.path("result").path("artifactUpdate"))
                .filter(update -> update.path("lastChunk").asBoolean()).findFirst().orElseThrow();
        assertThat(finalUpdate.path("append").asBoolean()).isFalse();
        var ui = uiParts(finalUpdate);
        assertThat(ui).hasSize(1);
        assertThat(ui.getFirst().path("data")).isEqualTo(json.valueToTree(QiqiA2aChartA2ui.payload(QiqiA2aChartA2ui.operations(artifact))));
        assertThat(finalUpdate.toString()).contains("qiqi-report.md", "text/markdown", "tool_use", "tool_result");
        var history = getTask(client, "test-owner");
        assertThat(uiParts(history)).containsExactlyElementsOf(ui);
        assertThat(frames.toString() + history).doesNotContain(QiqiA2aA2uiBridge.MARKER, QiqiA2aReportBridge.MARKER, "/api/charts/");
        if (type.equals("bar")) {
            Files.createDirectories(Path.of("target/a2ui-wire-fixtures"));
            Files.writeString(Path.of("target/a2ui-wire-fixtures/stream-and-task.json"),
                    json.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("stream", frames, "getTask", history)));
        }
    }

    @Test void blockingAndReportFileDisabledPathsStillDeliverTheChart() throws Exception {
        var client = client(chart("line"), false);
        assertThat(uiParts(json.valueToTree(stream(client)))).hasSize(1);
        var blocking = read(client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer test-owner")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendMessage")).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody());
        assertThat(uiParts(blocking)).hasSize(1);
        assertThat(blocking.toString()).doesNotContain("qiqi-report.md", QiqiA2aA2uiBridge.MARKER);
    }

    @Test void rejectsUnauthenticatedAndOtherUsersTaskReads() throws Exception {
        var client = client(chart("bar"), false);
        client.post().uri("/a2a").header("A2A-Version", "1.0").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request("SendStreamingMessage")).exchange().expectStatus().isUnauthorized();
        assertThat(task.get()).isNull();
        stream(client);
        var rejected = getTask(client, "test-other");
        assertThat(rejected.path("error").path("code").asInt()).isEqualTo(-32001);
        assertThat(uiParts(rejected)).isEmpty();
    }

    @Test void fullSixtyPointArtifactSurvivesSdkTransportAndHistory() throws Exception {
        var artifact = QiqiA2aChartMarkdownTest.chart("bar", IntStream.rangeClosed(1, 60)
                .mapToObj(i -> Map.<String, Object>of("department", "部门" + i, "orders", i)).toList(), null);
        var client = client(artifact, false);
        var ui = uiParts(json.valueToTree(stream(client)));
        assertThat(ui).hasSize(1);
        var values = ui.getFirst().path("data").path("a2ui_operations").get(2).path("updateDataModel").path("value");
        assertThat(values.path("categories").size()).isEqualTo(60);
        assertThat(values.path("series0").get(59).asInt()).isEqualTo(60);
        assertThat(uiParts(getTask(client, "test-owner"))).containsExactlyElementsOf(ui);
    }

    @Test void oversizedChartKeepsItsCompleteReportWithoutAnInvalidUiPacket() throws Exception {
        var artifact = QiqiA2aChartMarkdownTest.chart("bar", IntStream.rangeClosed(1, 61)
                .mapToObj(i -> Map.<String, Object>of("department", "部门" + i, "orders", i)).toList(), null);
        var frames = json.valueToTree(stream(client(artifact, false)));
        assertThat(uiParts(frames)).isEmpty();
        assertThat(frames.toString()).contains("部门61", "1–60", "完整数据见报告");
    }
}
