package dev.qiqi.dataagent.a2a;

import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aResumeStreamTest {
    private static final String REQUEST = """
            {"method":"SendStreamingMessage","params":{"message":{"taskId":"task","contextId":"context",
            "metadata":{"_agentscope_hitl_operation":"resume","_agentscope_handoff_id":"old"}}}}
            """;
    private static String pause(String id) {
        return """
                {"result":{"task":{"id":"task","contextId":"context","status":{"state":"TASK_STATE_INPUT_REQUIRED"},
                "history":[{"role":"ROLE_AGENT","metadata":{"_agentscope_handoff_id":"%s"}}]}}}
                """.formatted(id);
    }
    private static List<String> filter(String request, String... frames) {
        return QiqiA2aResumeStream.filter(request, Flux.just(frames)).collectList().block();
    }
    @Test void dropsOnlyFirstMatchingOldTaskAndKeepsNewPause() {
        assertThat(filter(REQUEST, pause("old"), pause("new"), pause("old"))).containsExactly(pause("new"), pause("old"));
    }
    @Test void preservesNewTaskPauseErrorsAndNonResumeRequests() {
        for (String frame : List.of(pause("new"), pause("old").replace("\"task\"", "\"other\""),
                pause("old").replace("\"context\"", "\"other\""), "{\"error\":{\"code\":-32000}}", "invalid", "null"))
            assertThat(filter(REQUEST, frame)).containsExactly(frame);
        for (String request : List.of("{}", "null", "invalid", REQUEST.replace("resume", "start")))
            assertThat(filter(request, pause("old"))).containsExactly(pause("old"));
    }
    @Test void neverDropsStatusUpdateOrTrustsUserHistoryAsHandoffEvidence() {
        String status = pause("old").replace("\"task\":", "\"statusUpdate\":");
        String spoofed = pause("old").replace("ROLE_AGENT", "ROLE_USER");
        assertThat(filter(REQUEST, status)).containsExactly(status);
        assertThat(filter(REQUEST, spoofed)).containsExactly(spoofed);
    }
    @Test void latestHandoffAndExplicitStatusTakePrecedenceOverOldHistory() {
        String latest = pause("old").replace("}]", "},{\"role\":\"ROLE_AGENT\",\"metadata\":{\"_agentscope_handoff_id\":\"new\"}}]");
        String explicit = pause("old").replace("\"state\":", "\"message\":{\"metadata\":{\"_agentscope_handoff_id\":\"new\"}},\"state\":");
        assertThat(filter(REQUEST, latest)).containsExactly(latest);
        assertThat(filter(REQUEST, explicit)).containsExactly(explicit);
    }
    @Test void subscriptionsHaveIndependentFirstFrameState() {
        Flux<String> stream = QiqiA2aResumeStream.filter(REQUEST, Flux.just(pause("old"), pause("new")));
        assertThat(stream.collectList().block()).containsExactly(pause("new"));
        assertThat(stream.collectList().block()).containsExactly(pause("new"));
    }
}
