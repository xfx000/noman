package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.auth.*;
import io.agentscope.core.a2a.server.card.ConfigurableAgentCard;
import io.agentscope.core.a2a.server.executor.runner.*;
import io.agentscope.core.a2a.server.hitl.*;
import io.agentscope.core.a2a.server.transport.TransportProperties;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aTransportTest {
    private final AtomicReference<AgentRequestOptions> called = new AtomicReference<>();
    private final AtomicReference<List<Msg>> received = new AtomicReference<>();
    private WebTestClient client() {
        return client(false);
    }
    private WebTestClient client(boolean pauseAgain) {
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "qiqi-test"; }
            public String getAgentDescription() { return "Contract test"; }
            public void stop(String taskId) {}
            public HitlDurabilityCapability hitlDurabilityCapability() { return HitlDurabilityCapability.LOCAL; }
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                called.set(options);
                received.set(QiqiA2aFileBridge.restore(messages, options));
                if (messages.getFirst().getTextContent().equals("plan")) return Flux.just(QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("reply",
                        List.of(ToolUseBlock.builder().id("plan-call").name("submit_analysis_plan")
                                .input(Map.of("title", "销售分析", "metrics", List.of("收入"), "tables", List.of("sales"),
                                        "sections", List.of(Map.of("title", "销售趋势", "items", List.of("按月比较"))),
                                        "deliverables", List.of(Map.of("title", "趋势图", "detail", "折线图")))).build()))));
                if (pauseAgain) return Flux.just(new RequireUserConfirmEvent("reply-next",
                        List.of(ToolUseBlock.builder().id("next-call").name("submit_analysis_plan")
                                .input(Map.of("title", "下一步分析")).build())));
                return Flux.just(new TextBlockDeltaEvent("reply", "text", "你好，"),
                        new TextBlockDeltaEvent("reply", "text", "FSB"),
                        new AgentResultEvent(new AssistantMessage("你好，FSB")), new AgentEndEvent("reply"));
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("qiqi-test").url("http://localhost/a2a")
                        .version("1").defaultInputModes(QiqiA2aAttachments.INPUT_MODES).defaultOutputModes(List.of("text/plain")).build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> {
                    if (!request.getBearerToken().orElse("").equals("test-wat")) throw new A2aAuthException(401, "WAT_INVALID");
                    return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), "2");
                })
                .hitlServerProperties(HitlServerProperties.builder().enabled(true).durability(HitlServerProperties.Durability.LOCAL).build())
                .build();
        return WebTestClient.bindToController(new QiqiA2aController(server)).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
    }
    private static String request(String method) {
        return """
                {"jsonrpc":"2.0","id":"request-1","method":"%s","params":{"message":{"messageId":"m1",
                "role":"ROLE_USER","parts":[{"text":"hello"}],"metadata":{"userId":"admin"}}}}
                """.formatted(method);
    }
    @Test void cardUsesA2a10Interfaces() {
        client().get().uri("/.well-known/agent-card.json").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.supportedInterfaces[0].protocolBinding").isEqualTo("JSONRPC")
                .jsonPath("$.supportedInterfaces[0].protocolVersion").isEqualTo("1.0")
                .jsonPath("$.supportedInterfaces[0].url").isEqualTo("http://localhost:80/a2a");
    }
    @Test void rejectsUnauthenticatedBeforeOpeningSse() {
        client().post().uri("/a2a").contentType(MediaType.APPLICATION_JSON).bodyValue(request("SendStreamingMessage"))
                .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("WAT_INVALID");
        assertThat(called.get()).isNull();
    }
    @Test void streamsProtocolJsonAndUsesVerifiedIdentity() {
        var response = client().post().uri("/a2a").header("Authorization", "Bearer test-wat")
                .header("A2A-Version", "1.0").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request("SendStreamingMessage")).exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM).expectBody(String.class).returnResult();
        assertThat(response.getResponseBody()).contains("你好，", "FSB", "TASK_STATE_COMPLETED").doesNotContain("Internal conversion error");
        assertThat(called.get().getUserId()).isEqualTo("2");
        assertThat(called.get().getA2aPrincipal().getUsername()).isEqualTo("fsb");
    }
    @Test void a2a10RawFileReachesRunnerWithFilenameAndBytes() throws Exception {
        var json = new ObjectMapper();
        var request = json.readTree(request("SendStreamingMessage"));
        String encoded = Base64.getEncoder().encodeToString("地区,收入\n华东,42\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ((com.fasterxml.jackson.databind.node.ArrayNode) request.path("params").path("message").path("parts"))
                .addObject().put("raw", encoded).put("filename", "收入.csv").put("mediaType", "text/csv");
        assertThat(send(client(), request.toString())).contains("TASK_STATE_COMPLETED").doesNotContain(encoded, "_qiqi_inline_files");
        // The company SDK may split one wire message into a Msg per part.
        var content = received.get().stream().flatMap(message -> message.getContent().stream()).toList();
        var file = (DataBlock) content.stream().filter(block -> block instanceof DataBlock).findFirst().orElseThrow();
        assertThat(file.getName()).isEqualTo("收入.csv");
        var source = (Base64Source) file.getSource();
        assertThat(source.getMediaType()).isEqualTo("text/csv");
        assertThat(source.getData()).isEqualTo(encoded);
    }
    @Test void localHitlUsesFsbHandoffContractAndResumesTheSameTask() throws Exception {
        verifyResume(false);
    }
    @Test void resumeStillDeliversANewConfirmationToUnmodifiedFsb() throws Exception {
        verifyResume(true);
    }
    private void verifyResume(boolean pauseAgain) throws Exception {
        var client = client(pauseAgain);
        var json = new ObjectMapper();
        var start = json.readTree(request("SendStreamingMessage"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) start.path("params")).set("metadata", json.valueToTree(Map.of(
                "_agentscope_next_resume_token", "test-resume-token-with-at-least-32-chars")));
        ((com.fasterxml.jackson.databind.node.ObjectNode) start.path("params").path("message").path("parts").get(0)).put("text", "plan");
        String first = send(client, start.toString());
        assertThat(first).contains("TASK_STATE_INPUT_REQUIRED", "_agentscope_handoff_id", "_agentscope_pending_tools");
        JsonNode pause = frames(first).stream().map(frame -> frame.path("result").path("statusUpdate"))
                .filter(event -> event.path("status").path("state").asText().equals("TASK_STATE_INPUT_REQUIRED")).findFirst().orElseThrow();
        JsonNode metadata = pause.path("status").path("message").path("metadata");
        if (!metadata.has("_agentscope_handoff_id")) metadata = pause.path("metadata");
        assertThat(metadata.path("_agentscope_pending_tools").get(0).path("prompt").asText())
                .contains("销售分析", "收入", "sales", "销售趋势", "按月比较", "趋势图", "折线图", "\n\n", "\n- ");
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/a2a-plan-handoff.json"), pause.toString());
        String task = pause.path("taskId").asText();
        String context = pause.path("contextId").asText();
        String resume = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "resume-1", "method", "SendStreamingMessage",
                "params", Map.of("message", Map.of("messageId", "m2", "role", "ROLE_USER", "taskId", task, "contextId", context,
                        "parts", List.of(Map.of("text", "A2A HITL resume")), "metadata", Map.of(
                            "_agentscope_hitl_operation", "resume", "_agentscope_handoff_id", metadata.path("_agentscope_handoff_id").asText(),
                            "_agentscope_hitl_responses", List.of(Map.of("responseType", "user-confirmation", "toolCallId", "plan-call", "approved", true, "permissionRules", List.of())))),
                    "metadata", Map.of("_agentscope_resume_token", "test-resume-token-with-at-least-32-chars",
                            "_agentscope_next_resume_token", "next-resume-token-with-at-least-32-chars"))));
        String result = send(client, resume);
        assertThat(result).doesNotContain("TASK_STATE_FAILED");
        if (pauseAgain) {
            JsonNode next = frames(result).stream().map(frame -> frame.path("result").path("statusUpdate"))
                    .filter(event -> event.path("status").path("state").asText().equals("TASK_STATE_INPUT_REQUIRED"))
                    .findFirst().orElseThrow();
            assertThat(next.path("status").path("message").path("metadata").path("_agentscope_handoff_id").asText())
                    .isNotBlank().isNotEqualTo(metadata.path("_agentscope_handoff_id").asText());
            assertThat(result).contains("next-call");
        } else {
            assertThat(result).contains("TASK_STATE_COMPLETED").doesNotContain("TASK_STATE_INPUT_REQUIRED");
        }
        assertThat(called.get().getTaskId()).isEqualTo(task);
        assertThat(called.get().getSessionId()).isEqualTo(context);
    }
    private String send(WebTestClient client, String body) {
        return client.post().uri("/a2a").header("Authorization", "Bearer test-wat").header("A2A-Version", "1.0")
                .header("A2A-Extensions", "https://agentscope.io/a2a/extensions/durable-hitl/v1")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseBody()
                // Unmodified FSB stops at any paused Task, not just a status update.
                .takeUntil(frame -> ((frame.contains("\"statusUpdate\"") || frame.contains("\"task\"")) && (frame.contains("TASK_STATE_INPUT_REQUIRED")
                        || frame.contains("TASK_STATE_COMPLETED") || frame.contains("TASK_STATE_FAILED"))) || frame.contains("\"error\""))
                .map(frame -> "data:" + frame + "\n").collectList().map(frames -> String.join("", frames)).block(Duration.ofSeconds(10));
    }
    private List<JsonNode> frames(String body) throws Exception {
        var result = new ArrayList<JsonNode>();
        for (String line : body.split("\n")) if (line.startsWith("data:")) result.add(new ObjectMapper().readTree(line.substring(5)));
        return result;
    }
}
