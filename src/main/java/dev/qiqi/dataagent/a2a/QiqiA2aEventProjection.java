package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.observability.RunTrace;
import dev.qiqi.dataagent.web.StreamEvent;
import io.agentscope.core.event.*;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import java.util.List;
import java.util.Map;

/** Matches the native UI's privacy boundary: public narration + sanitized execution, never raw reasoning/tools. */
final class QiqiA2aEventProjection {
    private final ObjectMapper json = new ObjectMapper();
    AgentEvent prepare(AgentEvent raw) {
        return raw instanceof RequireUserConfirmEvent confirmation ? QiqiA2aPlanPrompt.project(confirmation) : raw;
    }
    List<AgentEvent> events(AgentEvent raw, RunTrace trace) {
        if (raw instanceof TextBlockDeltaEvent text)
            return List.of(new TextBlockDeltaEvent(text.getReplyId(), text.getBlockId(), text.getDelta()));
        if (raw instanceof AgentResultEvent result) {
            trace.accept(new StreamEvent("AGENT_END", Map.of()));
            trace.complete();
            var safe = result.getResult().withContent(result.getResult().getContent().stream()
                    .filter(TextBlock.class::isInstance).map(ContentBlock.class::cast).toList()).withMetadata(Map.of());
            return List.of(snapshot(trace), new AgentResultEvent(safe));
        }
        if (raw instanceof AgentEndEvent) {
            trace.complete();
            return List.of();
        }
        if (raw instanceof RequireUserConfirmEvent || raw instanceof RequestStopEvent
                || raw instanceof ExceedMaxItersEvent) return List.of(snapshot(trace), raw);
        // Tool boundaries publish the same sanitized, toolCallId-keyed journal used by Qiqi's native UI.
        if (raw.getType().getValue().equals("TOOL_RESULT_END") || raw.getType().getValue().equals("TOOL_CALL_END"))
            return List.of(snapshot(trace));
        return List.of();
    }
    private AgentEvent snapshot(RunTrace trace) {
        try {
            return new DataBlockDeltaEvent(trace.id(), "qiqi-execution", json.writeValueAsString(
                    Map.of("type", "qiqi.execution.v1", "execution", trace.execution().snapshot())));
        } catch (JsonProcessingException error) { throw new IllegalStateException("Unable to encode execution projection"); }
    }
}
