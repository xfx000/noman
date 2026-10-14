package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.chart.ChartArtifactStore;
import dev.qiqi.dataagent.observability.ExecutionJournal;
import dev.qiqi.dataagent.observability.RunTrace;
import dev.qiqi.dataagent.web.StreamEvent;
import io.agentscope.core.event.*;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ContentBlock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Matches the native UI's privacy boundary: public narration + sanitized execution, never raw reasoning/tools. */
final class QiqiA2aEventProjection {
    private final ChartArtifactStore charts;
    private final String owner;
    private final QiqiA2aPublicToolEvents tools = new QiqiA2aPublicToolEvents();

    QiqiA2aEventProjection(ChartArtifactStore charts, String owner) {
        this.charts = charts;
        this.owner = owner;
    }

    AgentEvent prepare(AgentEvent raw) {
        return raw instanceof RequireUserConfirmEvent confirmation ? QiqiA2aPlanPrompt.project(confirmation) : raw;
    }
    List<AgentEvent> events(AgentEvent raw, RunTrace trace) {
        if (raw instanceof TextBlockDeltaEvent text)
            return List.of(new TextBlockDeltaEvent(text.getReplyId(), text.getBlockId(), text.getDelta()));
        if (raw instanceof AgentResultEvent result) {
            // A missing result is an SDK protocol failure, not a successful empty report.
            if (result.getResult() == null) return List.of(raw);
            trace.accept(new StreamEvent("AGENT_END", Map.of()));
            trace.complete();
            String answer = result.getResult().getTextContent();
            // The SDK emits the final artifact with append=false. Keep the report complete on the wire and in history.
            var execution = trace.execution().snapshot();
            String report = report(answer == null ? "" : answer, execution);
            Map<String, Object> metadata = Map.of();
            if (hasCompletedAnalysis(answer, execution)) {
                if (report.getBytes(StandardCharsets.UTF_8).length <= QiqiA2aReportBridge.MAX_BYTES)
                    metadata = QiqiA2aReportBridge.metadata(report);
                else report += "\n\n" + QiqiA2aReportBridge.TOO_LARGE;
            }
            List<ContentBlock> content = new ArrayList<>(tools.snapshot());
            content.add(TextBlock.builder().text(report).build());
            var safe = result.getResult().withContent(content).withMetadata(metadata);
            return List.of(new AgentResultEvent(safe));
        }
        if (raw instanceof AgentEndEvent) {
            trace.complete();
            return List.of();
        }
        if (raw instanceof RequireUserConfirmEvent) return List.of(raw);
        if (raw instanceof RequestStopEvent || raw instanceof ExceedMaxItersEvent) {
            String message = raw instanceof RequestStopEvent ? "分析已停止。" : "达到分析轮数上限，保留已完成的步骤。";
            return List.of(new TextBlockDeltaEvent(trace.id(), "status", message), raw);
        }
        // Only allowlisted public tool summaries reach the SDK. Raw thinking and raw tool deltas do not.
        return tools.accept(raw);
    }

    private static boolean hasCompletedAnalysis(String answer, ExecutionJournal.Snapshot execution) {
        if (answer == null || answer.isBlank() || !"SUCCEEDED".equals(execution.status())) return false;
        return !execution.evidence().isEmpty() || !execution.charts().isEmpty()
                || execution.tools().stream().anyMatch(tool -> "SUCCEEDED".equals(tool.status())
                        && Set.of("execute_sql", "analyze_file", "generate_chart").contains(tool.name()));
    }

    private String report(String answer, ExecutionJournal.Snapshot execution) {
        StringBuilder text = new StringBuilder(answer.strip());
        Set<String> rendered = new HashSet<>();
        for (var chart : execution.charts()) {
            String id = chart.path("id").asText();
            if (id.isBlank() || !rendered.add(id)) continue;
            try {
                // The display snapshot caps arrays at 30 entries; use the complete, owner-scoped stored artifact.
                text.append(QiqiA2aChartMarkdown.render(charts.require(owner, id)));
            } catch (RuntimeException error) {
                text.append("\n\n图表暂无法展示，已有分析结论仍可使用。查询证据：")
                        .append(QiqiA2aMarkdown.inline(chart.path("queryId").asText()));
            }
        }
        return text.toString().strip();
    }
}
