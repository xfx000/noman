package dev.qiqi.dataagent.observability;

import dev.qiqi.dataagent.web.StreamEvent;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class LangfuseRunExporterTest {
    @Test void emitsMetadataOnlyForA2aRunAndDoesNotDuplicate() {
        var memory = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(memory)).build()) {
            var exporter = new LangfuseRunExporter(provider.get("test"), "gpt-test");
            var trace = new RunTrace(42, "a2a-fsb-session", false);
            trace.accept(new StreamEvent("MODEL_CALL_START", Map.of("replyId", "model-1")));
            trace.accept(new StreamEvent("MODEL_CALL_END", Map.of("replyId", "model-1",
                    "usage", Map.of("inputTokens", 12, "outputTokens", 3, "cachedTokens", 2))));
            trace.accept(new StreamEvent("TOOL_RESULT_START", Map.of("toolCallId", "tool-1", "toolCallName", "execute_sql")));
            trace.accept(new StreamEvent("TOOL_RESULT_TEXT_DELTA", Map.of("toolCallId", "tool-1", "delta", "private-row")));
            trace.accept(new StreamEvent("TOOL_RESULT_END", Map.of("toolCallId", "tool-1", "state", "success")));
            trace.accept(new StreamEvent("TEXT_BLOCK_DELTA", Map.of("delta", "private-answer")));
            trace.accept(new StreamEvent("AGENT_END", Map.of()));
            trace.complete();

            exporter.publish(trace);
            exporter.publish(trace);
            var spans = memory.getFinishedSpanItems();
            assertThat(spans).hasSize(3);
            assertThat(spans).extracting(span -> span.getName()).containsExactly(
                    "qiqi.model", "qiqi.tool.execute_sql", "qiqi.a2a.turn");
            assertThat(spans.getFirst().getAttributes().get(AttributeKey.stringKey("langfuse.observation.type")))
                    .isEqualTo("generation");
            assertThat(spans.getFirst().getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")))
                    .isEqualTo(12L);
            assertThat(spans.getFirst().getParentSpanId()).isEqualTo(spans.getLast().getSpanId());
            assertThat(spans).allSatisfy(span -> {
                assertThat(span.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input"))).isNull();
                assertThat(span.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output"))).isNull();
            });
            assertThat(spans.toString()).doesNotContain("private-row", "private-answer", "a2a-fsb-session");
        }
    }

    @Test void normalizesOnlyOtlpHttpTraceEndpoints() {
        assertThat(LangfuseConfiguration.normalizeEndpoint("https://cloud.langfuse.com/api/public/otel/"))
                .isEqualTo("https://cloud.langfuse.com/api/public/otel/v1/traces");
    }
}
