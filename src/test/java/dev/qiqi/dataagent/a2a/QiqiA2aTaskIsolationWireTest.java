package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import static org.assertj.core.api.Assertions.*;

/** Real SDK request/stream handling; only synthetic identities and data, with no external calls. */
class QiqiA2aTaskIsolationWireTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger authCalls = new AtomicInteger();
    private final AtomicInteger runCalls = new AtomicInteger();
    private final AtomicInteger stopCalls = new AtomicInteger();
    private final Map<String, Sinks.One<Boolean>> running = new ConcurrentHashMap<>();
    private static final String RESUME = "synthetic-resume-token-at-least-32-characters";

    private WebTestClient client() {
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "isolation-test"; }
            public String getAgentDescription() { return "Synthetic task authorization"; }
            public HitlDurabilityCapability hitlDurabilityCapability() { return HitlDurabilityCapability.LOCAL; }
            public void stop(String task) { stopCalls.incrementAndGet(); running.get(task).tryEmitValue(true); }
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                runCalls.incrementAndGet();
                String text = messages.getFirst().getTextContent();
                if (text.equals("plan")) return Flux.just(new RequireUserConfirmEvent("pause", List.of(ToolUseBlock.builder()
                        .id("plan-call").name("submit_analysis_plan").input(Map.of("title", "Synthetic plan")).build())));
                if (text.equals("hold")) {
                    Sinks.One<Boolean> done = Sinks.one(); running.put(options.getTaskId(), done);
                    return Flux.concat(Flux.<AgentEvent>just(new TextBlockDeltaEvent("r", "text", "synthetic-working")), Flux.<AgentEvent>never())
                            .takeUntilOther(done.asMono()).concatWith(Flux.just(new RequestStopEvent("r")));
                }
                return Flux.just(new AgentResultEvent(new AssistantMessage("private-answer-for-" + options.getUserId())));
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("isolation-test").url("http://localhost/a2a").version("1").build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .hitlServerProperties(HitlServerProperties.builder().enabled(true).durability(HitlServerProperties.Durability.LOCAL).build())
                .authResolver(request -> {
                    authCalls.incrementAndGet();
                    String user = request.getBearerToken().orElse("");
                    if (!Set.of("owner", "other").contains(user)) throw new A2aAuthException(401, "WAT_INVALID");
                    return A2aAuthentication.delegated(A2aPrincipal.authenticated("external-" + user,
                            Map.of("agentId", "fsb:0", "watUserId", user, "identityNamespace", "synthetic-production")), user.equals("owner") ? "1001" : "1002");
                }).build();
        return WebTestClient.bindToController(new QiqiA2aController(server)).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
    }
    private ObjectNode message(String text, String context) {
        ObjectNode root = envelope("SendStreamingMessage");
        ObjectNode params = (ObjectNode) root.path("params");
        ObjectNode message = params.putObject("message");
        message.put("messageId", UUID.randomUUID().toString()).put("role", "ROLE_USER");
        if (context != null) message.put("contextId", context);
        message.putArray("parts").addObject().put("text", text);
        params.putObject("metadata").put("_agentscope_next_resume_token", RESUME);
        return root;
    }
    private ObjectNode envelope(String method) {
        ObjectNode root = json.createObjectNode().put("jsonrpc", "2.0").put("id", UUID.randomUUID().toString()).put("method", method);
        root.putObject("params"); return root;
    }
    private ObjectNode taskRequest(String method, String task) {
        ObjectNode request = envelope(method); ((ObjectNode) request.path("params")).put("id", task); return request;
    }
    private List<JsonNode> call(WebTestClient client, String user, JsonNode body) {
        return client.post().uri("/a2a").header("Authorization", "Bearer " + user).header("A2A-Version", "1.0")
                .header("A2A-Extensions", "https://agentscope.io/a2a/extensions/durable-hitl/v1")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body.toString()).exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseBody().map(this::read)
                .takeUntil(frame -> frame.has("error") || frame.toString().contains("synthetic-working")
                        || terminal(frame.path("result").path("statusUpdate").path("status").path("state").asText())
                        || terminal(frame.path("result").path("task").path("status").path("state").asText()))
                .collectList().block(Duration.ofSeconds(10));
    }
    private static boolean terminal(String state) { return Set.of("TASK_STATE_COMPLETED", "TASK_STATE_INPUT_REQUIRED", "TASK_STATE_CANCELED", "TASK_STATE_FAILED").contains(state); }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception error) { throw new IllegalStateException(error); } }
    private JsonNode status(List<JsonNode> frames) {
        return frames.stream().map(frame -> frame.path("result").path("statusUpdate")).filter(node -> !node.isMissingNode()).reduce((a,b) -> b).orElseThrow();
    }
    private void denied(List<JsonNode> result, int code) {
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().path("error").path("code").asInt()).as(result.toString()).isEqualTo(code);
        assertThat(result.toString()).doesNotContain("private-answer", "_agentscope_pending_tools");
    }
    @Test void sameFsbCallerCannotGetCancelSubscribeOrResumeAnotherUsersTaskEvenWithForgedMetadata() {
        var client = client();
        try {
            var started = call(client, "owner", message("hold", "sess-a2a"));
            String task = started.stream().map(frame -> frame.path("result").path("task").path("id").asText()).filter(id -> !id.isBlank()).findFirst().orElseThrow();
            int runs = runCalls.get();
            for (String method : List.of("GetTask", "CancelTask", "SubscribeToTask")) {
                var request = taskRequest(method, task);
                denied(call(client, "other", request), -32001);
            }
            var resume = message("continue", "sess-a2a");
            ((ObjectNode) resume.path("params").path("message")).put("taskId", task);
            ((ObjectNode) resume.path("params").path("message")).putObject("metadata")
                    .put("userId", "1001").put("agentId", "external-owner").put("watUserId", "owner")
                    .put("sessionId", "sess-a2a").put("agentscope.a2a.effectiveUserId", "1001");
            denied(call(client, "other", resume), -32001);
            ObjectNode aliasMessage = (ObjectNode) resume.path("params").path("message");
            aliasMessage.set("task_id", aliasMessage.remove("taskId"));
            aliasMessage.set("context_id", aliasMessage.remove("contextId"));
            denied(call(client, "other", resume), -32001);
            assertThat(runCalls.get()).isEqualTo(runs);
            assertThat(stopCalls.get()).isZero();
            assertThat(call(client, "owner", taskRequest("GetTask", task)).toString()).contains("TASK_STATE_WORKING");
            var snapshot = client.post().uri("/a2a").header("Authorization", "Bearer owner").header("A2A-Version", "1.0")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(taskRequest("SubscribeToTask", task).toString())
                    .exchange().expectStatus().isOk().returnResult(String.class).getResponseBody().next().map(this::read)
                    .block(Duration.ofSeconds(10));
            assertThat(snapshot.path("result").path("task").path("id").asText()).isEqualTo(task);
            assertThat(stopCalls.get()).isZero();
            assertThat(call(client, "owner", taskRequest("CancelTask", task)).toString()).contains("TASK_STATE_CANCELED");
            assertThat(stopCalls.get()).isEqualTo(1);
        } finally { running.values().forEach(sink -> sink.tryEmitValue(true)); }
    }
    @Test void fsbCustomContextWorksForMultipleUsersAndCanonicalContextCanBeReplayedWithSingleAuthentication() {
        var client = client();
        var first = status(call(client, "owner", message("hello", "sess-a2a")));
        assertThat(authCalls.get()).isEqualTo(1);
        var second = status(call(client, "other", message("hello", "sess-a2a")));
        String canonical = first.path("contextId").asText();
        assertThat(canonical).hasSize(48).isNotEqualTo(second.path("contextId").asText());
        assertThat(status(call(client, "owner", message("hello again", canonical))).path("contextId").asText()).isEqualTo(canonical);
        denied(call(client, "other", message("steal context", canonical)), -32001);
        assertThat(authCalls.get()).isEqualTo(4);
    }
    @Test void realHitlResumeRequiresOwnerTaskAndMatchingContextAndKeepsTheSameTask() {
        var client = client();
        var pause = status(call(client, "owner", message("plan", "fsb-session-original")));
        String task = pause.path("taskId").asText();
        String context = pause.path("contextId").asText();
        JsonNode meta = pause.path("status").path("message").path("metadata");
        var resume = message("A2A HITL resume", context);
        ObjectNode params = (ObjectNode) resume.path("params");
        ((ObjectNode) params.path("message")).put("taskId", task).set("metadata", json.valueToTree(Map.of(
                "_agentscope_hitl_operation", "resume", "_agentscope_handoff_id", meta.path("_agentscope_handoff_id").asText(),
                "_agentscope_hitl_responses", List.of(Map.of("responseType", "user-confirmation", "toolCallId", "plan-call", "approved", true, "permissionRules", List.of())))));
        ((ObjectNode) params.path("metadata")).put("_agentscope_resume_token", RESUME).put("_agentscope_next_resume_token", "next-synthetic-resume-token-at-least-32-characters");
        denied(call(client, "other", resume), -32001);
        var wrongContext = resume.deepCopy(); ((ObjectNode) wrongContext.path("params").path("message")).put("contextId", "different-session");
        denied(call(client, "owner", wrongContext), -32001);
        var missingTask = resume.deepCopy(); ((ObjectNode) missingTask.path("params").path("message")).remove("taskId");
        denied(call(client, "owner", missingTask), -32001);
        var missingContext = resume.deepCopy(); ((ObjectNode) missingContext.path("params").path("message")).remove("contextId");
        denied(call(client, "owner", missingContext), -32001);
        assertThat(runCalls.get()).isEqualTo(1);
        var completed = status(call(client, "owner", resume));
        assertThat(completed.path("taskId").asText()).isEqualTo(task);
        assertThat(completed.path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
        assertThat(call(client, "owner", taskRequest("GetTask", task)).toString()).contains("private-answer-for-1001");
    }
    @Test void listAndPushChannelsAreExplicitlyUnsupportedAndLegacyUnregisteredTasksStayInaccessible() {
        var client = client();
        denied(call(client, "owner", envelope("ListTasks")), -32004);
        for (String method : List.of("CreateTaskPushNotificationConfig", "GetTaskPushNotificationConfig", "ListTaskPushNotificationConfigs", "DeleteTaskPushNotificationConfig")) {
            var request = envelope(method);
            ObjectNode params = (ObjectNode) request.path("params");
            params.put("taskId", "legacy-shared-admin-task");
            if (!method.equals("ListTaskPushNotificationConfigs")) params.put("id", "synthetic-config");
            if (method.equals("CreateTaskPushNotificationConfig")) params.put("url", "https://example.invalid/callback");
            denied(call(client, "owner", request), -32004);
        }
        for (String method : List.of("GetTask", "CancelTask", "SubscribeToTask"))
            denied(call(client, "owner", taskRequest(method, "legacy-shared-admin-task")), -32001);
        var push = message("hello", "sess");
        ((ObjectNode) push.path("params")).putObject("configuration").putObject("taskPushNotificationConfig").put("url", "https://example.invalid/callback");
        var denied = call(client, "owner", push);
        assertThat(denied.toString()).contains("error");
        assertThat(runCalls.get()).isZero();
    }
}
