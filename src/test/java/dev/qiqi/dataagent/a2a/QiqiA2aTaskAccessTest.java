package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.server.auth.*;
import java.time.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aTaskAccessTest {
    private final ObjectMapper json = new ObjectMapper();
    private final QiqiA2aTaskAccess access = new QiqiA2aTaskAccess();
    private A2aAuthentication auth(String user) {
        return A2aAuthentication.delegated(A2aPrincipal.authenticated("fsb", Map.of()), user);
    }
    private String send(String context, String task, String metadata) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendStreamingMessage\",\"params\":{\"message\":{\"contextId\":\""
                + context + "\"" + (task == null ? "" : ",\"taskId\":\"" + task + "\"") + ",\"metadata\":" + metadata + "}}}";
    }
    private String taskFrame(String id, String context) {
        return "{\"result\":{\"task\":{\"id\":\"" + id + "\",\"contextId\":\"" + context + "\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}}";
    }
    @Test void clientContextsAreStablePerPrincipalAndLocalUserAndCanonicalReplayIsIdempotent() throws Exception {
        var a = access.admit(send("sess-a2a", null, "{}"), auth("2"));
        var b = access.admit(send("sess-a2a", null, "{}"), auth("3"));
        assertThat(a.context()).hasSize(48).isNotEqualTo(b.context());
        assertThat(access.admit(send("sess-a2a", null, "{}"), auth("2")).context()).isEqualTo(a.context());
        assertThat(access.admit(send(a.context(), null, "{}"), auth("2")).context()).isEqualTo(a.context());
        assertThatThrownBy(() -> access.admit(send(a.context(), null, "{}"), auth("3"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThat(json.readTree(a.wire()).path("params").path("message").path("contextId").asText()).isEqualTo(a.context());
    }
    @Test void onlyServerTaskResultsCanClaimOwnershipAndTaskContextCannotBeSubstituted() {
        var a = access.admit(send("session", null, "{}"), auth("2"));
        assertThatThrownBy(() -> access.admit(send("session", "old-shared-admin-task", "{}"), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        access.observe(a, taskFrame("task", a.context()));
        assertThat(access.admit(send("session", "task", "{}"), auth("2")).task()).isEqualTo("task");
        assertThatThrownBy(() -> access.admit(send("different", "task", "{}"), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThatThrownBy(() -> access.admit(send("session", "task", "{\"userId\":\"2\"}"), auth("3"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        var b = access.admit(send("session", null, "{}"), auth("3"));
        assertThatThrownBy(() -> access.observe(b, taskFrame("task", b.context()))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThatThrownBy(() -> access.observe(b, taskFrame("foreign-context", a.context()))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
    }
    @Test void errorResponsesNeverClaimTasksAndSnakeCaseAliasesCannotBypassChecks() {
        var a = access.admit(send("session", null, "{}"), auth("2"));
        access.observe(a, "{\"error\":{\"code\":-1},\"result\":{\"task\":{\"id\":\"spoof\",\"contextId\":\"" + a.context() + "\"}}}");
        assertThatThrownBy(() -> access.admit(send("session", "spoof", "{}"), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        access.observe(a, taskFrame("task", a.context()));
        assertThat(access.admit(send("session", "task", "{}").replace("contextId", "context_id").replace("taskId", "task_id"), auth("2")).context()).isEqualTo(a.context());
        assertThatThrownBy(() -> access.admit(send("session", "task", "{}").replace("taskId", "task_id"), auth("3"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
    }
    @Test void resumeTokensWithoutBothTaskAndContextAreRejectedBeforeSdkDurableRecovery() {
        for (String metadata : new String[]{"{\"_agentscope_hitl_operation\":\"resume\"}", "{\"_agentscope_resume_token\":\"token\"}"}) {
            assertThatThrownBy(() -> access.admit(send("session", null, metadata), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
            assertThatThrownBy(() -> access.admit(send("", "old", metadata), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        }
    }
    @Test void listPushUnknownMethodsAndUntrustedIdentityFailClosed() {
        for (String method : new String[]{"ListTasks", "CreateTaskPushNotificationConfig", "GetTaskPushNotificationConfig", "ListTaskPushNotificationConfigs", "DeleteTaskPushNotificationConfig", "FutureTaskApi"})
            assertThatThrownBy(() -> access.admit("{\"method\":\"" + method + "\",\"params\":{}}", auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThatThrownBy(() -> access.admit(send("s", null, "{}"), A2aAuthentication.anonymous())).isInstanceOf(A2aAuthException.class);
        assertThatThrownBy(() -> access.admit(send("s", null, "{}").replace("\"message\":", "\"configuration\":{\"taskPushNotificationConfig\":{\"url\":\"https://example.invalid\"}},\"message\":"), auth("2")))
                .isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
    }
    @Test void expiredAndRestartedTaskOwnershipFailsClosedButNewRoundsKeepTheStableContext() {
        AtomicLong time = new AtomicLong(0);
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return Instant.ofEpochMilli(time.get()); }
        };
        var bounded = new QiqiA2aTaskAccess(clock);
        var first = bounded.admit(send("session", null, "{}"), auth("2"));
        bounded.observe(first, taskFrame("task", first.context()));
        time.set(Duration.ofHours(24).toMillis());
        assertThatThrownBy(() -> bounded.admit(send("session", "task", "{}"), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThat(bounded.admit(send("session", null, "{}"), auth("2")).context()).isEqualTo(first.context());
        var restarted = new QiqiA2aTaskAccess(clock);
        assertThatThrownBy(() -> restarted.admit(send(first.context(), "task", "{}"), auth("2"))).isInstanceOf(QiqiA2aTaskAccess.Rejected.class);
        assertThat(restarted.admit(send(first.context(), null, "{}"), auth("2")).context()).isEqualTo(first.context());
    }
}
