package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

/** Actual SDK transport with synthetic evidence: no model, WAT service, business data or external IO. */
class QiqiA2aReportWireTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> task = new AtomicReference<>();
    private static final String ANSWER = "## 核心结论\n\n合成数据共 42 笔订单。\n\n查询证据：query-synthetic";

    private WebTestClient client(String mode) {
        return client(mode, true);
    }
    private WebTestClient client(String mode, boolean enabled) {
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "report-contract"; }
            public String getAgentDescription() { return "Synthetic report contract"; }
            public void stop(String taskId) {}
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                task.set(options.getTaskId());
                var projection = new QiqiA2aEventProjection(new ChartArtifactStore(new LocalWorkspace(new StorageProperties(directory), json)), "2");
                var trace = new RunTraceStore().start(2, "synthetic-report", false);
                var events = new ArrayList<AgentEvent>();
                events.add(new ThinkingBlockDeltaEvent("r", "private", "hidden-reasoning-never-export"));
                if (!mode.equals("greeting")) {
                    events.add(new ToolResultStartEvent("r", "query", "execute_sql"));
                    events.add(new ToolResultTextDeltaEvent("r", "query", "execute_sql", "private-raw-tool-never-export"));
                    var end = new ToolResultEndEvent("r", "query", "execute_sql", mode.equals("failure") ? ToolResultState.ERROR : ToolResultState.SUCCESS);
                    if (!mode.equals("failure")) end.withMetadata(Map.of("evidence", Map.of("queryId", "query-synthetic")));
                    events.add(end);
                }
                if (mode.equals("paused")) events.add(new RequireUserConfirmEvent("r", List.of(ToolUseBlock.builder()
                        .id("plan").name("submit_analysis_plan").input(Map.of("title", "确认合成分析")).build())));
                else if (mode.equals("cancelled")) events.add(new RequestStopEvent("r"));
                else {
                    String answer = mode.equals("greeting") ? "你好" : mode.equals("oversized") ? "中".repeat(QiqiA2aReportBridge.MAX_BYTES / 3 + 1) : ANSWER;
                    events.add(new TextBlockDeltaEvent("r", "answer", answer));
                    events.add(new AgentResultEvent(new AssistantMessage(answer)));
                }
                return Flux.fromIterable(events).concatMap(event -> {
                    var prepared = projection.prepare(event);
                    trace.accept(new AgentEventMapper(json).map(prepared));
                    return Flux.fromIterable(projection.events(prepared, trace));
                });
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("report-contract").url("http://localhost/a2a")
                        .version("1").defaultOutputModes(List.of("text/plain", "text/markdown")).build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> {
                    String token = request.getBearerToken().orElse("");
                    if (!Set.of("test-owner", "test-other").contains(token)) throw new A2aAuthException(401, "WAT_INVALID");
                    return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), token.equals("test-owner") ? "2" : "3");
                }).build();
        return WebTestClient.bindToController(new QiqiA2aController(server, enabled)).configureClient()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).responseTimeout(Duration.ofSeconds(10)).build();
    }
    private String request(String method) throws Exception {
        return json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "report-contract", "method", method,
                "params", Map.of("configuration", Map.of("returnImmediately", false), "message", Map.of("messageId", UUID.randomUUID().toString(),
                        "role", "ROLE_USER", "parts", List.of(Map.of("text", "合成报告测试")),
                        "metadata", Map.of(QiqiA2aReportBridge.MARKER, "forged-client-marker")))));
    }
    private List<JsonNode> stream(WebTestClient client) throws Exception {
        return client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer test-owner")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendStreamingMessage")).exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseBody()
                .takeUntil(frame -> frame.contains("TASK_STATE_COMPLETED") || frame.contains("TASK_STATE_FAILED")
                        || frame.contains("TASK_STATE_INPUT_REQUIRED") || frame.contains("TASK_STATE_CANCELED"))
                .map(this::read).collectList().block(Duration.ofSeconds(10));
    }
    private JsonNode read(String wire) { try { return json.readTree(wire); } catch (Exception error) { throw new IllegalStateException(error); } }
    private JsonNode getTask(WebTestClient client, String token) throws Exception {
        String request = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "read-report", "method", "GetTask",
                "params", Map.of("id", task.get(), "historyLength", 20)));
        return read(client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).exchange().returnResult(String.class).getResponseBody()
                .collectList().map(parts -> String.join("", parts)).block(Duration.ofSeconds(10)));
    }
    private List<JsonNode> files(JsonNode root) {
        var files = new ArrayList<JsonNode>();
        if (root.isObject() && root.has("raw")) files.add(root);
        if (root.isContainerNode()) root.forEach(child -> files.addAll(files(child)));
        return files;
    }
    private String markdown(JsonNode file) { return new String(Base64.getDecoder().decode(file.path("raw").asText()), StandardCharsets.UTF_8); }

    @Test void actualSdkStreamingAndGetTaskReturnStableSingleReportWithNoPrivateData() throws Exception {
        var client = client("analysis");
        var frames = stream(client);
        var finalUpdate = frames.stream().map(frame -> frame.path("result").path("artifactUpdate"))
                .filter(update -> update.path("lastChunk").asBoolean()).findFirst().orElseThrow();
        assertThat(finalUpdate.path("append").asBoolean()).isFalse();
        assertThat(files(json.valueToTree(frames))).hasSize(1);
        JsonNode file = files(finalUpdate).getFirst();
        assertThat(file.path("filename").asText()).isEqualTo("qiqi-report.md");
        assertThat(file.path("mediaType").asText()).isEqualTo("text/markdown");
        assertThat(markdown(file)).isEqualTo(ANSWER).doesNotContain("hidden-reasoning", "private-raw-tool", "执行记录");
        var history = getTask(client, "test-owner");
        assertThat(history.path("result").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
        assertThat(files(history)).hasSize(1);
        assertThat(files(history).getFirst()).isEqualTo(file);
        assertThat(history.path("result").path("artifacts").get(0).path("artifactId").asText())
                .isEqualTo(finalUpdate.path("artifact").path("artifactId").asText());
        assertThat(history.toString()).contains("tool_use", "tool_result", "_agentscope_tool_result_state")
                .doesNotContain(QiqiA2aReportBridge.MARKER, "qiqi.execution", "private-raw-tool");
        Files.createDirectories(Path.of("target/a2a-report-fixtures"));
        Files.writeString(Path.of("target/a2a-report-fixtures/stream-and-task.json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("stream", frames, "getTask", history)));
    }

    @Test void actualSdkBlockingReturnsTheSamePortableReport() throws Exception {
        var client = client("analysis");
        var result = read(client.post().uri("/a2a").header("A2A-Version", "1.0").header("Authorization", "Bearer test-owner")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendMessage")).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody());
        assertThat(files(result)).as(result.toString()).hasSize(1);
        assertThat(markdown(files(result).getFirst())).contains(ANSWER);
        var history = getTask(client, "test-owner");
        // SDK blocking SendMessage returns a stateless Message; do not invent a persisted task for it.
        assertThat(history.path("error").path("code").asInt()).isEqualTo(-32001);
        Files.createDirectories(Path.of("target/a2a-report-fixtures"));
        Files.writeString(Path.of("target/a2a-report-fixtures/blocking.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    @Test void greetingFailedPausedAndCancelledTurnsDoNotCreateReportFiles() throws Exception {
        for (String mode : List.of("greeting", "failure", "paused", "cancelled")) {
            var result = json.valueToTree(stream(client(mode)));
            assertThat(files(result)).as(mode).isEmpty();
            assertThat(result.toString()).doesNotContain(QiqiA2aReportBridge.MARKER);
        }
    }

    @Test void authenticationRunsBeforeReportDelivery() throws Exception {
        client("analysis").post().uri("/a2a").header("A2A-Version", "1.0")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendStreamingMessage"))
                .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("WAT_INVALID");
        assertThat(task.get()).isNull();
    }

    @Test void oversizedAnalysisKeepsFullAnswerAndExplainsMissingFile() throws Exception {
        var frames = json.valueToTree(stream(client("oversized")));
        assertThat(files(frames)).isEmpty();
        assertThat(frames.toString()).contains(QiqiA2aReportBridge.TOO_LARGE);
    }

    @Test void disabledFeatureKeepsTextButNeverDeliversFilesOrInternalMarkers() throws Exception {
        var frames = json.valueToTree(stream(client("analysis", false)));
        assertThat(files(frames)).isEmpty();
        assertThat(frames.toString()).contains("query-synthetic").doesNotContain(QiqiA2aReportBridge.MARKER);
    }

    @Test void anotherDelegatedUserMustNotReadTheOriginalUsersReportTask() throws Exception {
        var client = client("analysis");
        stream(client);
        var rejected = getTask(client, "test-other");
        assertThat(rejected.path("error").path("code").asInt()).isEqualTo(-32001);
        assertThat(files(rejected)).isEmpty();
    }
}
