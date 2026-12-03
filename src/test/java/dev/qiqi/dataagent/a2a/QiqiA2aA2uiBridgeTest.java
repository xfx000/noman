package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aA2uiBridgeTest {
    private final ObjectMapper json = new ObjectMapper();
    private Map<String, Object> payload() {
        return QiqiA2aChartA2ui.payload(QiqiA2aChartA2ui.operations(QiqiA2aChartMarkdownTest.chart("bar",
                List.of(Map.of("department", "研发部", "orders", 120)), null)));
    }
    private ObjectNode entity() {
        return json.valueToTree(Map.of("artifactId", "chart-artifact", "parts", List.of(Map.of("text", "分析结论")),
                "metadata", QiqiA2aA2uiBridge.metadata(payload())));
    }
    private ObjectNode frame() {
        return json.valueToTree(Map.of("jsonrpc", "2.0", "id", "test", "result", Map.of("artifactUpdate",
                Map.of("artifact", entity(), "lastChunk", true, "append", false))));
    }
    private JsonNode output(JsonNode input) throws Exception {
        return json.readTree(QiqiA2aA2uiBridge.outbound(input.toString()));
    }

    @Test void emitsTypedDataPartAndKeepsTextAndFilePartsUnchanged() throws Exception {
        var frame = frame();
        var parts = (com.fasterxml.jackson.databind.node.ArrayNode) frame.path("result").path("artifactUpdate").path("artifact").path("parts");
        parts.addObject().put("raw", "cmVwb3J0").put("filename", "report.md").put("mediaType", "text/markdown");
        var result = output(frame);
        var actual = result.path("result").path("artifactUpdate").path("artifact").path("parts");
        assertThat(actual.size()).isEqualTo(3);
        assertThat(actual.get(0).path("text").asText()).isEqualTo("分析结论");
        assertThat(actual.get(1).path("raw").asText()).isEqualTo("cmVwb3J0");
        assertThat(actual.get(2).path("mediaType").asText()).isEqualTo("application/a2ui+json");
        assertThat(actual.get(2).path("data")).isEqualTo(json.valueToTree(payload()));
        assertThat(result.toString()).doesNotContain(QiqiA2aA2uiBridge.MARKER, "proof");
        assertThat(output(result)).isEqualTo(result);
    }

    @Test void ignoresIntermediateAndTamperedMarkersAndStripsIncomingMarkers() throws Exception {
        var partial = frame();
        ((ObjectNode) partial.path("result").path("artifactUpdate")).put("lastChunk", false);
        assertThat(output(partial).toString()).doesNotContain("a2ui_operations", QiqiA2aA2uiBridge.MARKER);
        var tampered = frame();
        ((ObjectNode) tampered.path("result").path("artifactUpdate").path("artifact").path("metadata").path(QiqiA2aA2uiBridge.MARKER))
                .put("payload", "{\"a2ui_operations\":[{}]}");
        assertThat(output(tampered).toString()).doesNotContain("a2ui_operations", QiqiA2aA2uiBridge.MARKER);
        assertThat(QiqiA2aA2uiBridge.inbound(frame().toString())).doesNotContain(QiqiA2aA2uiBridge.MARKER, "a2ui_operations")
                .contains("分析结论");
    }

    @Test void emitsSameDataForCompletedTaskAndNestedBlockingMessageButNotPausedTask() throws Exception {
        var task = json.valueToTree(Map.of("id", "task", "status", Map.of("state", "TASK_STATE_COMPLETED"), "artifacts", List.of(entity())));
        var completed = output(json.valueToTree(Map.of("result", task)));
        assertThat(completed.path("result").path("artifacts").get(0).path("parts").get(1).path("data"))
                .isEqualTo(json.valueToTree(payload()));
        ((ObjectNode) task.path("status")).put("state", "TASK_STATE_INPUT_REQUIRED");
        assertThat(output(json.valueToTree(Map.of("result", Map.of("task", task)))).toString()).doesNotContain("a2ui_operations");
        var message = json.valueToTree(Map.of("role", "ROLE_AGENT", "parts", List.of(Map.of("text", "分析结论",
                "metadata", Map.of("_agentscope_msg_id", "reply"))), "metadata", Map.of("reply", QiqiA2aA2uiBridge.metadata(payload()))));
        assertThat(output(json.valueToTree(Map.of("result", Map.of("message", message)))).path("result").path("message").path("parts").get(1).path("data"))
                .isEqualTo(json.valueToTree(payload()));
    }
}
