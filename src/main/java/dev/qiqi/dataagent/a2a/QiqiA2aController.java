package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.auth.A2aAuthException;
import io.agentscope.core.a2a.server.transport.jsonrpc.JsonRpcTransportWrapper;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** WebFlux transport; authentication finishes before choosing JSON or committing SSE headers. */
@RestController
@ConditionalOnProperty(name = "qiqi.a2a.enabled", havingValue = "true")
public class QiqiA2aController {
    private final AgentScopeA2aServer server;
    private final ObjectMapper json = new ObjectMapper();
    QiqiA2aController(AgentScopeA2aServer server) { this.server = server; }

    @GetMapping(value = "/.well-known/agent-card.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public String card() {
        // A2A 1.0 wire JSON uses protobuf oneofs (not Jackson's Java record shape).
        try { return JsonFormat.printer().print(ProtoUtils.ToProto.agentCard(server.getAgentCard())); }
        catch (InvalidProtocolBufferException error) { throw new IllegalStateException("Unable to encode A2A card"); }
    }

    @PostMapping(value = "/a2a", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<?>> handle(@RequestBody String body, @RequestHeader Map<String, String> headers) {
        // WAT lookup and the SDK's blocking JSON-RPC handler must not run on the Netty event loop.
        return Mono.fromCallable(() -> {
            Object result = server.getTransportWrapper("JSONRPC", JsonRpcTransportWrapper.class)
                    .handleRequest(QiqiA2aFileBridge.normalize(body), headers, Map.of());
            if (result instanceof Flux<?> events) {
                Flux<String> frames = events.map(event -> event instanceof String text ? text : encode(event));
                Flux<ServerSentEvent<String>> sse = QiqiA2aResumeStream.filter(body, frames)
                        .map(frame -> ServerSentEvent.<String>builder().event("jsonrpc").data(frame).build());
                return (ResponseEntity<?>) ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(sse);
            }
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(result instanceof String ? result : encode(result));
        }).subscribeOn(Schedulers.boundedElastic());
    }
    @ExceptionHandler(A2aAuthException.class)
    ResponseEntity<?> authError(A2aAuthException error) {
        return ResponseEntity.status(error.getHttpStatus()).body(Map.of("error", error.getCode()));
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Unable to encode A2A response"); }
    }
}
