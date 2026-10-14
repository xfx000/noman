package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aReportBridgeTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode artifact(String markdown) {
        return json.valueToTree(Map.of("artifactId", "stable-artifact", "name", "agent-response",
                "parts", List.of(Map.of("text", markdown)), "metadata", QiqiA2aReportBridge.metadata(markdown)));
    }
    private String frame(String markdown, boolean lastChunk) throws Exception {
        return json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "test", "result", Map.of("artifactUpdate",
                Map.of("taskId", "task", "contextId", "context", "artifact", artifact(markdown),
                        "append", !lastChunk, "lastChunk", lastChunk))));
    }
    private JsonNode read(String wire) throws Exception { return json.readTree(wire); }

    @Test void finalArtifactKeepsTextAndAddsOnePortableFileIdempotently() throws Exception {
        String markdown = "## 核心结论\n\n研发部 120，产品部 80。\n\n查询证据：q-test";
        String output = QiqiA2aReportBridge.outbound(frame(markdown, true));
        var entity = read(output).path("result").path("artifactUpdate").path("artifact");
        assertThat(entity.path("artifactId").asText()).isEqualTo("stable-artifact");
        assertThat(entity.path("parts").size()).isEqualTo(2);
        assertThat(entity.path("parts").get(0).path("text").asText()).isEqualTo(markdown);
        var file = entity.path("parts").get(1);
        assertThat(file.path("filename").asText()).isEqualTo("qiqi-report.md");
        assertThat(file.path("mediaType").asText()).isEqualTo("text/markdown");
        assertThat(new String(Base64.getDecoder().decode(file.path("raw").asText()), StandardCharsets.UTF_8)).isEqualTo(markdown);
        assertThat(output).doesNotContain(QiqiA2aReportBridge.MARKER);
        assertThat(read(QiqiA2aReportBridge.outbound(output))).isEqualTo(read(output));
    }

    @Test void ignoresIntermediateFramesAndForgedOrTamperedMarkers() throws Exception {
        assertThat(QiqiA2aReportBridge.outbound(frame("unfinished", false))).doesNotContain("\"raw\"");
        var tampered = read(frame("original", true));
        ((ObjectNode) tampered.path("result").path("artifactUpdate").path("artifact").path("parts").get(0)).put("text", "modified");
        assertThat(QiqiA2aReportBridge.outbound(tampered.toString())).doesNotContain("\"raw\"", QiqiA2aReportBridge.MARKER);
        var forged = read(frame("original", true));
        ((ObjectNode) forged.path("result").path("artifactUpdate").path("artifact").path("metadata"))
                .put(QiqiA2aReportBridge.MARKER, "client-chosen-signature");
        assertThat(QiqiA2aReportBridge.outbound(forged.toString())).doesNotContain("\"raw\"");
    }

    @Test void stripsAllClientMarkersWithoutChangingUserTextOrErrors() throws Exception {
        var request = json.valueToTree(Map.of("jsonrpc", "2.0", "method", "SendMessage", "params", Map.of(
                "metadata", QiqiA2aReportBridge.metadata("spoof"), "message", Map.of("parts", List.of(Map.of(
                        "text", "keep my text", "metadata", QiqiA2aReportBridge.metadata("spoof"))),
                        "metadata", QiqiA2aReportBridge.metadata("spoof")))));
        String sanitized = QiqiA2aReportBridge.inbound(request.toString());
        assertThat(sanitized).doesNotContain(QiqiA2aReportBridge.MARKER).contains("keep my text");
        assertThat(QiqiA2aReportBridge.inbound("not json")).isEqualTo("not json");
        String error = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"bad request\"}}";
        assertThat(read(QiqiA2aReportBridge.outbound(error))).isEqualTo(read(error));
    }

    @Test void completedTaskHistoryAndBlockingMessageUseTheSameFileAndPausedTasksDoNot() throws Exception {
        var task = json.valueToTree(Map.of("id", "task", "contextId", "context", "status", Map.of("state", "TASK_STATE_COMPLETED"),
                "artifacts", List.of(artifact("report")), "history", List.of(Map.of("role", "ROLE_USER", "parts", List.of(Map.of("text", "question"))))));
        String completed = QiqiA2aReportBridge.outbound(json.writeValueAsString(Map.of("result", task)));
        assertThat(read(completed).path("result").path("artifacts").get(0).path("parts").size()).isEqualTo(2);
        ((ObjectNode) task.path("status")).put("state", "TASK_STATE_INPUT_REQUIRED");
        assertThat(QiqiA2aReportBridge.outbound(json.writeValueAsString(Map.of("result", Map.of("task", task)))))
                .doesNotContain("\"raw\"");
        var message = json.valueToTree(Map.of("role", "ROLE_AGENT", "parts", List.of(Map.of("text", "report")),
                "metadata", QiqiA2aReportBridge.metadata("report")));
        assertThat(read(QiqiA2aReportBridge.outbound(json.writeValueAsString(Map.of("result", Map.of("message", message)))))
                .path("result").path("message").path("parts").size()).isEqualTo(2);
    }

    @Test void oversizedUtf8ReportIsNotTruncatedOrAttached() throws Exception {
        String markdown = "中".repeat(QiqiA2aReportBridge.MAX_BYTES / 3 + 1);
        var artifact = read(QiqiA2aReportBridge.outbound(frame(markdown, true))).path("result").path("artifactUpdate").path("artifact");
        assertThat(artifact.path("parts").size()).isEqualTo(1);
        assertThat(artifact.path("parts").get(0).path("text").asText()).startsWith(markdown).contains("超过 2 MiB", "未生成下载文件");
    }
}
