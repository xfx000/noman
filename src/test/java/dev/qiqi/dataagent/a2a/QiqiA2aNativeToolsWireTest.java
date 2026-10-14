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
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

/** SDK transport contracts use synthetic events only; never a model, external WAT or business data. */
class QiqiA2aNativeToolsWireTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private String taskId;

    private WebTestClient client(List<AgentEvent> raw, boolean fail) {
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "native-tools-contract"; }
            public String getAgentDescription() { return "Synthetic native tools"; }
            public void stop(String id) { }
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                taskId = options.getTaskId();
                var projection = new QiqiA2aEventProjection(new ChartArtifactStore(
                        new LocalWorkspace(new StorageProperties(directory), json)), "2");
                var trace = new RunTraceStore().start(2, "synthetic-tools", false);
                var source = Flux.fromIterable(raw).concatMap(event -> {
                    var prepared = projection.prepare(event);
                    trace.accept(new AgentEventMapper(json).map(prepared));
                    return Flux.fromIterable(projection.events(prepared, trace));
                });
                return fail ? source.concatWith(Flux.error(new IllegalStateException("synthetic execution failure"))) : source;
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("native-tools").url("http://localhost/a2a")
                        .version("1").defaultOutputModes(List.of("text/plain", "application/json")).build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), "2")).build();
        return WebTestClient.bindToController(new QiqiA2aController(server)).configureClient()
                .responseTimeout(Duration.ofSeconds(10)).build();
    }
    private JsonNode read(String text) { try { return json.readTree(text); } catch (Exception e) { throw new IllegalStateException(e); } }
    private List<JsonNode> stream(WebTestClient client) {
        return client.post().uri("/a2a").header("A2A-Version", "1.0").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"jsonrpc":"2.0","id":"synthetic","method":"SendStreamingMessage","params":{"message":{
                        "messageId":"synthetic-message","role":"ROLE_USER","parts":[{"text":"合成工具测试"}]}}}
                        """).exchange().expectStatus().isOk().returnResult(String.class).getResponseBody()
                .takeUntil(frame -> frame.contains("TASK_STATE_COMPLETED") || frame.contains("TASK_STATE_FAILED")
                        || frame.contains("TASK_STATE_INPUT_REQUIRED") || frame.contains("TASK_STATE_CANCELED"))
                .map(this::read).collectList().block(Duration.ofSeconds(10));
    }
    private JsonNode history(WebTestClient client) throws Exception {
        return read(client.post().uri("/a2a").header("A2A-Version", "1.0").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "history", "method", "GetTask",
                        "params", Map.of("id", taskId, "historyLength", 0))))
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody());
    }
    private List<JsonNode> parts(JsonNode root, String type) {
        var result = new ArrayList<JsonNode>();
        if (type.equals(root.path("metadata").path("_agentscope_block_type").asText())) result.add(root);
        if (root.isContainerNode()) root.forEach(child -> result.addAll(parts(child, type)));
        return result;
    }
    private List<AgentEvent> call(String name) {
        return new ArrayList<>(List.of(new ThinkingBlockDeltaEvent("r", "private", "hidden-thought-must-not-export"),
                new ToolCallStartEvent("r", "call-1", name),
                new ToolCallDeltaEvent("r", "call-1", name, "{\"secret\":\"raw-arguments-must-not-export\",\"sql\":\"select sensitive_rows\"}"),
                new ToolCallEndEvent("r", "call-1", name), new ToolResultStartEvent("r", "call-1", name),
                new ToolResultTextDeltaEvent("r", "call-1", name, "raw-results-must-not-export")));
    }

    @ParameterizedTest @ValueSource(strings = {"success", "error", "interrupted", "denied", "running", "missing"})
    void nativeStatesAndStableToolIdsSurviveFinalReplacementAndGetTask(String state) throws Exception {
        var raw = call("execute_sql");
        var end = new ToolResultEndEvent("r", "call-1", "execute_sql",
                state.equals("missing") ? null : ToolResultState.valueOf(state.toUpperCase(Locale.ROOT)));
        end.withMetadata(Map.of("authorization", "secret-metadata-must-not-export", "evidence",
                Map.of("queryId", "query-public", "rowCount", 42, "rows", List.of(Map.of("secret", "rows-must-not-export")))));
        raw.add(end);
        raw.add(new AgentResultEvent(new AssistantMessage("公开答案")));
        var client = client(raw, false);
        var frames = stream(client);
        JsonNode finalArtifact = frames.stream().map(f -> f.path("result").path("artifactUpdate"))
                .filter(u -> u.path("lastChunk").asBoolean()).findFirst().orElseThrow();
        assertThat(finalArtifact.path("append").asBoolean()).isFalse();
        var finalUse = parts(finalArtifact, "tool_use");
        var finalResult = parts(finalArtifact, "tool_result");
        assertThat(finalUse).hasSize(1);
        assertThat(finalResult).hasSize(1);
        assertThat(finalUse.getFirst().path("metadata").path("_agentscope_tool_call_id").asText()).isEqualTo("call-1");
        assertThat(finalResult.getFirst().path("metadata").path("_agentscope_tool_call_id").asText()).isEqualTo("call-1");
        if (state.equals("missing")) assertThat(finalResult.getFirst().path("metadata").has("_agentscope_tool_result_state")).isFalse();
        else assertThat(finalResult.getFirst().path("metadata").path("_agentscope_tool_result_state").asText()).isEqualTo(state);
        var stored = history(client).path("result").path("artifacts");
        assertThat(parts(stored, "tool_use")).hasSize(1);
        assertThat(parts(stored, "tool_result")).containsExactlyElementsOf(finalResult);
        String wire = json.valueToTree(frames).toString() + stored;
        assertThat(wire).doesNotContain("raw-arguments", "raw-results", "hidden-thought", "secret-metadata", "rows-must", "sensitive_rows", "qiqi.execution", "qiqi-progress", "执行记录");
        if (state.equals("success")) assertThat(finalResult.getFirst().toString()).contains("query-public", "42");
    }

    @Test void unknownToolHasOnlyPublicOperationAndStateNotRawData() throws Exception {
        var raw = call("unknown_tool");
        raw.add(new ToolResultEndEvent("r", "call-1", "unknown_tool", ToolResultState.SUCCESS));
        raw.add(new AgentResultEvent(new AssistantMessage("已完成")));
        var client = client(raw, false);
        stream(client);
        String wire = history(client).toString();
        assertThat(wire).contains("unknown_tool", "tool_use", "tool_result").doesNotContain("raw-", "hidden-thought", "sensitive_rows");
    }

    @Test void runningResultCanAdvanceToSuccessWithoutDuplicatingFinalTool() throws Exception {
        var raw = call("execute_sql");
        raw.add(new ToolResultEndEvent("r", "call-1", "execute_sql", ToolResultState.RUNNING));
        raw.add(new ToolResultEndEvent("r", "call-1", "execute_sql", ToolResultState.SUCCESS));
        raw.add(new ToolResultEndEvent("r", "call-1", "execute_sql", ToolResultState.SUCCESS));
        raw.add(new AgentResultEvent(new AssistantMessage("已完成")));
        var client = client(raw, false);
        var frames = json.valueToTree(stream(client));
        assertThat(parts(frames, "tool_result").stream().map(p -> p.path("metadata").path("_agentscope_tool_result_state").asText()))
                .contains("running", "success");
        assertThat(parts(history(client).path("result").path("artifacts"), "tool_result")).singleElement()
                .satisfies(p -> assertThat(p.path("metadata").path("_agentscope_tool_result_state").asText()).isEqualTo("success"));
    }

    @ParameterizedTest @ValueSource(strings = {"cancelled", "paused", "exception", "limit"})
    void unfinishedCallsNeverBecomeSuccessfulOnControlOrFailurePaths(String mode) {
        var raw = call("execute_sql");
        if (mode.equals("cancelled")) raw.add(new RequestStopEvent("USER_CANCELLED"));
        if (mode.equals("paused")) raw.add(new RequireUserConfirmEvent("r", List.of(ToolUseBlock.builder()
                .id("plan").name("submit_analysis_plan").input(Map.of("title", "公开计划")).build())));
        if (mode.equals("limit")) raw.add(new ExceedMaxItersEvent("r", 1, 1));
        var frames = json.valueToTree(stream(client(raw, mode.equals("exception"))));
        assertThat(parts(frames, "tool_use")).isNotEmpty();
        assertThat(parts(frames, "tool_result")).noneMatch(p -> "success".equals(p.path("metadata").path("_agentscope_tool_result_state").asText()));
        assertThat(frames.toString()).doesNotContain("raw-arguments", "raw-results", "hidden-thought", "qiqi.execution");
    }
}
