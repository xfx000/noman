package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import dev.qiqi.dataagent.chart.ChartArtifactStore;
import dev.qiqi.dataagent.observability.RunTrace;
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
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aPresentationTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    private ChartArtifactStore charts() { return new ChartArtifactStore(new LocalWorkspace(new StorageProperties(directory), json)); }
    private RunTrace trace() { return new RunTraceStore().start(2, "session", false); }
    private List<AgentEvent> project(QiqiA2aEventProjection projection, RunTrace trace, AgentEvent... events) {
        List<AgentEvent> result = new ArrayList<>();
        for (var raw : events) {
            var event = projection.prepare(raw);
            trace.accept(new AgentEventMapper(json).map(event));
            result.addAll(projection.events(event, trace));
        }
        return result;
    }
    private static String answer(List<AgentEvent> events) {
        return events.stream().filter(AgentResultEvent.class::isInstance).map(AgentResultEvent.class::cast)
                .findFirst().orElseThrow().getResult().getTextContent();
    }

    @Test void nativeToolEventsAreLiveDeduplicatedPrivateAndSurviveFinalReplacement() {
        var projection = new QiqiA2aEventProjection(charts(), "2");
        var result = project(projection, trace(),
                new ThinkingBlockDeltaEvent("r", "private", "hidden reasoning"),
                new ToolResultStartEvent("r", "query", "execute_sql"),
                new ToolResultStartEvent("r", "query", "execute_sql"),
                new ToolResultTextDeltaEvent("r", "query", "execute_sql", "secret=must-not-be-public"),
                new ToolResultEndEvent("r", "query", "execute_sql", ToolResultState.ERROR),
                new ToolResultEndEvent("r", "query", "execute_sql", ToolResultState.ERROR),
                new TextBlockDeltaEvent("r", "answer", "查询失败"),
                new AgentResultEvent(new AssistantMessage("查询失败")));
        String live = result.stream().filter(TextBlockDeltaEvent.class::isInstance).map(TextBlockDeltaEvent.class::cast)
                .map(TextBlockDeltaEvent::getDelta).reduce("", String::concat);
        assertThat(live).isEqualTo("查询失败");
        assertThat(result.stream().filter(ToolCallEndEvent.class::isInstance)).hasSize(1);
        assertThat(result.stream().filter(ToolResultEndEvent.class::isInstance)).hasSize(1);
        assertThat(result).noneMatch(DataBlockDeltaEvent.class::isInstance).noneMatch(ThinkingBlockDeltaEvent.class::isInstance);
        var finalMessage = result.stream().filter(AgentResultEvent.class::isInstance).map(AgentResultEvent.class::cast)
                .findFirst().orElseThrow().getResult();
        assertThat(finalMessage.getContentBlocks(ToolUseBlock.class)).extracting(ToolUseBlock::getId).containsExactly("query");
        assertThat(finalMessage.getContentBlocks(ToolResultBlock.class)).singleElement().satisfies(block -> {
            assertThat(block.getId()).isEqualTo("query");
            assertThat(block.getMetadata()).containsEntry("_agentscope_tool_result_state", "error");
        });
        assertThat(answer(result)).isEqualTo("查询失败");
        assertThat(json.valueToTree(result).toString()).doesNotContain("hidden reasoning", "must-not-be-public", "qiqi.execution", "qiqi-progress");
    }

    @Test void presentationStateDoesNotLeakAcrossRunsWithTheSameToolCallId() {
        var one = new QiqiA2aEventProjection(charts(), "2");
        var two = new QiqiA2aEventProjection(charts(), "3");
        for (var projection : List.of(one, two)) {
            assertThat(project(projection, trace(), new ToolResultStartEvent("r", "same-id", "analyze_file")))
                    .anyMatch(ToolCallEndEvent.class::isInstance);
        }
    }

    @Test void fullStoredChartSurvivesDisplaySnapshotTruncationAndOwnerChecks() {
        var artifact = QiqiA2aChartMarkdownTest.chart("bar", IntStream.rangeClosed(1, 40)
                .mapToObj(i -> Map.<String, Object>of("department", "部门" + i, "orders", i)).toList(), null);
        charts().save("2", artifact);
        var end = new ToolResultEndEvent("r", "chart", "generate_chart", ToolResultState.SUCCESS);
        end.withMetadata(Map.of("chart", artifact));
        var trace = trace();
        var events = project(new QiqiA2aEventProjection(charts(), "2"), trace, end,
                new AgentResultEvent(new AssistantMessage("报告完成")));
        assertThat(trace.execution().snapshot().charts().getFirst().path("option").path("xAxis").path("data").size()).isEqualTo(31);
        assertThat(answer(events)).contains("部门40", "| 部门40 | 40 |", "```mermaid").doesNotContain("其余项目已省略");
        var foreign = project(new QiqiA2aEventProjection(charts(), "3"), trace(), end,
                new AgentResultEvent(new AssistantMessage("报告完成")));
        assertThat(answer(foreign)).contains("图表暂无法展示").doesNotContain("部门40", "```mermaid");
    }

    @Test void actualSdkWireReplacesWithCompleteReportAndKeepsEarlierProgress() throws Exception {
        var artifact = QiqiA2aChartMarkdownTest.chart("horizontal_bar", List.of(
                Map.of("department", "产品部", "orders", 80), Map.of("department", "研发部", "orders", 120)), null);
        charts().save("2", artifact);
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "presentation-test"; }
            public String getAgentDescription() { return "Synthetic presentation contract"; }
            public void stop(String id) {}
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                var end = new ToolResultEndEvent("r", "chart", "generate_chart", ToolResultState.SUCCESS);
                end.withMetadata(Map.of("chart", artifact));
                var output = project(new QiqiA2aEventProjection(charts(), "2"), trace(),
                        new ToolResultStartEvent("r", "file", "analyze_file"),
                        new ToolResultEndEvent("r", "file", "analyze_file", ToolResultState.SUCCESS),
                        new ToolResultStartEvent("r", "chart", "generate_chart"), end,
                        new TextBlockDeltaEvent("r", "answer", "研发部订单量为 120，产品部为 80。"),
                        new AgentResultEvent(new AssistantMessage("研发部订单量为 120，产品部为 80。")));
                return Flux.fromIterable(output);
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("test").url("http://localhost/a2a")
                        .version("1").defaultInputModes(List.of("text/plain")).defaultOutputModes(List.of("text/markdown")).build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), "2")).build();
        var client = WebTestClient.bindToController(new QiqiA2aController(server)).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
        String request = """
                {"jsonrpc":"2.0","id":"presentation","method":"SendStreamingMessage","params":{"message":{
                "messageId":"m1","role":"ROLE_USER","parts":[{"text":"使用合成数据验证展示"}]}}}
                """;
        var frames = client.post().uri("/a2a").header("A2A-Version", "1.0").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request).exchange().expectStatus().isOk().returnResult(String.class).getResponseBody()
                .takeUntil(frame -> frame.contains("TASK_STATE_COMPLETED") || frame.contains("TASK_STATE_FAILED"))
                .map(frame -> { try { return json.readTree(frame); } catch (Exception error) { throw new RuntimeException(error); } })
                .collectList().block(Duration.ofSeconds(10));
        assertThat(frames).isNotEmpty();
        String wire = json.writeValueAsString(frames);
        assertThat(wire).contains("TASK_STATE_COMPLETED", "tool_use", "tool_result", "xychart-beta horizontal")
                .doesNotContain("qiqi.execution.v1", "qiqi-progress", "### 执行记录");
        var replacement = frames.stream().map(frame -> frame.path("result").path("artifactUpdate"))
                .filter(update -> update.path("lastChunk").asBoolean()).findFirst().orElseThrow();
        assertThat(replacement.path("append").asBoolean()).isFalse();
        assertThat(replacement.toString()).contains("tool_use", "tool_result", "```mermaid", "产品部", "研发部");
        Files.createDirectories(Path.of("target/a2a-render-fixtures"));
        Files.writeString(Path.of("target/a2a-render-fixtures/wire.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(frames));
    }
}
