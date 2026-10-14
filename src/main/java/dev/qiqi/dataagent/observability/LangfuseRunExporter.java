package dev.qiqi.dataagent.observability;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Exports only run metadata: no prompts, replies, SQL, tool arguments/results, WAT or user identity. */
final class LangfuseRunExporter {
    private static final Logger log = LoggerFactory.getLogger(LangfuseRunExporter.class);
    private final Tracer tracer;
    private final String modelName;
    private final Map<String, Instant> submitted = new ConcurrentHashMap<>();

    LangfuseRunExporter(Tracer tracer, String modelName) {
        this.tracer = tracer;
        this.modelName = modelName;
    }

    void publish(RunTrace trace) {
        if (tracer == null || trace.running()) return;
        RunTrace.Telemetry run = trace.telemetry();
        if (submitted.putIfAbsent(run.runId(), Instant.now()) != null) return;
        if (submitted.size() > 5000) {
            Instant cutoff = Instant.now().minusSeconds(3600);
            submitted.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
        }
        try {
            emit(run);
            log.info("[langfuse] run queued for export runId={}", run.runId());
        } catch (RuntimeException error) {
            submitted.remove(run.runId());
            // Never log the exception body: OTel exporter errors may include request configuration.
            log.warn("[langfuse] could not queue runId={} ({})", run.runId(), error.getClass().getSimpleName());
        }
    }

    private void emit(RunTrace.Telemetry run) {
        String traceName = "qiqi." + run.source() + ".turn";
        Span root = tracer.spanBuilder(traceName).setNoParent().setStartTimestamp(run.startedAt()).startSpan();
        root.setAttribute("langfuse.observation.type", "agent");
        common(root, run, traceName);
        try {
            for (RunTrace.TelemetryOperation op : run.operations()) {
                boolean model = "model".equals(op.kind());
                String name = model ? "qiqi.model" : "qiqi.tool." + op.name();
                Span span = tracer.spanBuilder(name).setParent(Context.root().with(root))
                        .setStartTimestamp(op.startedAt()).startSpan();
                span.setAttribute("langfuse.observation.type", model ? "generation" : "tool");
                common(span, run, traceName);
                if (model) {
                    span.setAttribute("langfuse.observation.model.name", modelName);
                    span.setAttribute("gen_ai.usage.input_tokens", op.inputTokens());
                    span.setAttribute("gen_ai.usage.output_tokens", op.outputTokens());
                    span.setAttribute("langfuse.observation.metadata.cached_tokens", Long.toString(op.cachedTokens()));
                }
                if ("FAILED".equals(op.status())) span.setStatus(StatusCode.ERROR);
                if (op.errorCode() != null) span.setAttribute("langfuse.observation.status_message", op.errorCode());
                span.end(later(op.startedAt(), op.endedAt()));
            }
            if ("FAILED".equals(run.status()) || "INCOMPLETE".equals(run.status())) root.setStatus(StatusCode.ERROR);
            if (run.errorCode() != null) root.setAttribute("langfuse.observation.status_message", run.errorCode());
        } finally {
            root.end(later(run.startedAt(), run.endedAt()));
        }
    }

    private static void common(Span span, RunTrace.Telemetry run, String traceName) {
        span.setAttribute("langfuse.trace.name", traceName);
        span.setAttribute("langfuse.trace.metadata.run_id", run.runId());
        span.setAttribute("langfuse.trace.metadata.source", run.source());
        span.setAttribute("langfuse.trace.metadata.status", run.status());
        span.setAttribute("langfuse.trace.metadata.online", Boolean.toString(run.online()));
        if (run.errorCode() != null) span.setAttribute("langfuse.trace.metadata.error_code", run.errorCode());
    }

    private static Instant later(Instant start, Instant end) {
        return end.isBefore(start) ? start : end;
    }
}
