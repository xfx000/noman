package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import reactor.core.publisher.Flux;

/** Hide only the SDK's first, already-consumed pause snapshot from a resume response. */
final class QiqiA2aResumeStream {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HANDOFF = "_agentscope_handoff_id";

    static Flux<String> filter(String request, Flux<String> frames) {
        try {
            JsonNode root = JSON.readTree(request);
            if (root == null || !"SendStreamingMessage".equals(root.path("method").asText())) return frames;
            JsonNode message = root.path("params").path("message");
            if (!"resume".equals(message.path("metadata").path("_agentscope_hitl_operation").asText())) return frames;
            String task = message.path("taskId").asText();
            String context = message.path("contextId").asText();
            String handoff = message.path("metadata").path(HANDOFF).asText();
            if (task.isBlank() || context.isBlank() || handoff.isBlank()) return frames;
            // index() is per subscription; never share mutable state across users or requests.
            return frames.index().filter(frame -> frame.getT1() != 0 || !isOldPause(frame.getT2(), task, context, handoff))
                    .map(frame -> frame.getT2());
        } catch (JsonProcessingException error) {
            return frames; // Preserve SDK parse/validation errors verbatim.
        }
    }

    private static boolean isOldPause(String frame, String taskId, String contextId, String handoffId) {
        try {
            JsonNode root = JSON.readTree(frame);
            if (root == null || root.has("error")) return false;
            JsonNode task = root.path("result").path("task");
            if (!taskId.equals(task.path("id").asText()) || !contextId.equals(task.path("contextId").asText())
                    || !"TASK_STATE_INPUT_REQUIRED".equals(task.path("status").path("state").asText())) return false;
            String current = "";
            // SDK 2.0.1 stores the previous handoff in agent history, not Task.status.message.
            for (JsonNode entry : task.path("history")) {
                if ("ROLE_AGENT".equals(entry.path("role").asText()) && entry.path("metadata").has(HANDOFF))
                    current = entry.path("metadata").path(HANDOFF).asText();
            }
            JsonNode statusMetadata = task.path("status").path("message").path("metadata");
            if (statusMetadata.has(HANDOFF)) current = statusMetadata.path(HANDOFF).asText();
            return handoffId.equals(current);
        } catch (JsonProcessingException error) {
            return false;
        }
    }
}
