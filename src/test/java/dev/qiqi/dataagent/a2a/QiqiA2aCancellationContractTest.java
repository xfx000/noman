package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.auth.*;
import io.agentscope.core.a2a.server.card.ConfigurableAgentCard;
import io.agentscope.core.a2a.server.executor.runner.*;
import io.agentscope.core.a2a.server.transport.TransportProperties;
import io.agentscope.core.event.*;
import io.agentscope.core.message.Msg;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import static org.assertj.core.api.Assertions.*;

/** Real SDK protocol behavior; scripted runner, no model or external service. */
class QiqiA2aCancellationContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> task = new AtomicReference<>();
    private final AtomicInteger stopCalls = new AtomicInteger();
    private final Sinks.One<Boolean> stop = Sinks.one();
    private final CountDownLatch finished = new CountDownLatch(1);

    private WebTestClient client() {
        AgentRunner runner = new AgentRunner() {
            public String getAgentName() { return "cancel-test"; }
            public String getAgentDescription() { return "Local cancellation contract"; }
            public void stop(String id) {
                assertThat(id).isEqualTo(task.get());
                stopCalls.incrementAndGet();
                stop.tryEmitValue(true);
            }
            public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
                task.set(options.getTaskId());
                return Flux.concat(Flux.<AgentEvent>just(new TextBlockDeltaEvent("reply", "text", "started")), Flux.<AgentEvent>never())
                        .takeUntilOther(stop.asMono())
                        .concatWith(Flux.just(new RequestStopEvent("reply")))
                        .doFinally(signal -> finished.countDown());
            }
        };
        var server = AgentScopeA2aServer.builder(runner)
                .agentCard(new ConfigurableAgentCard.Builder().name("cancel-test").version("1").url("http://localhost/a2a").build())
                .withTransport(TransportProperties.builder("JSONRPC").host("localhost").port(80).path("/a2a").build())
                .authResolver(request -> {
                    if (!request.getBearerToken().orElse("").equals("test-wat")) throw new A2aAuthException(401, "WAT_INVALID");
                    return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), "2");
                }).build();
        return WebTestClient.bindToController(new QiqiA2aController(server)).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
    }
    private JsonNode request(WebTestClient client, String method) throws Exception {
        String body = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "control", "method", method,
                "params", Map.of("id", task.get())));
        String result = client.post().uri("/a2a").header("Authorization", "Bearer test-wat").header("A2A-Version", "1.0")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        return json.readTree(result);
    }
    @Test void closingSseDoesNotCancelExecutionButExplicitCancelTaskDoes() throws Exception {
        var client = client();
        try {
            String start = """
                    {"jsonrpc":"2.0","id":"start","method":"SendStreamingMessage","params":{"message":{
                    "messageId":"m1","role":"ROLE_USER","parts":[{"text":"run"}]}}}
                    """;
            // Cancel the HTTP response subscription only after execution has emitted text.
            var frames = client.post().uri("/a2a").header("Authorization", "Bearer test-wat").header("A2A-Version", "1.0")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(start).exchange().expectStatus().isOk()
                    .returnResult(String.class).getResponseBody().takeUntil(frame -> frame.contains("started"))
                    .collectList().block(Duration.ofSeconds(10));
            assertThat(frames).anyMatch(frame -> frame.contains("started"));
            assertThat(task.get()).isNotBlank();
            assertThat(request(client, "GetTask").path("result").path("status").path("state").asText())
                    .isEqualTo("TASK_STATE_WORKING");
            assertThat(stopCalls.get()).isZero();
            assertThat(finished.getCount()).isEqualTo(1);
            var canceled = request(client, "CancelTask");
            assertThat(canceled.path("result").path("status").path("state").asText()).as(canceled.toString())
                    .isEqualTo("TASK_STATE_CANCELED");
            assertThat(stopCalls.get()).isEqualTo(1);
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            stop.tryEmitValue(true); // Always release the scripted runner, including assertion failures.
        }
    }
}
