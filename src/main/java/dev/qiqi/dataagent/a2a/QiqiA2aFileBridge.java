package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.agentscope.core.a2a.server.executor.runner.AgentRequestOptions;
import io.agentscope.core.message.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** SDK 2.0.1 drops non-media FileParts. Preserve standard wire files until the authenticated runner. */
final class QiqiA2aFileBridge {
    private static final String KEY = "_qiqi_inline_files";
    private static final ObjectMapper JSON = new ObjectMapper();

    static String normalize(String body) {
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null || !Set.of("SendMessage", "SendStreamingMessage").contains(root.path("method").asText())) return body;
            if (!(root.path("params") instanceof ObjectNode params)) return body;
            // Never trust a caller-supplied internal envelope; rebuild it exclusively from wire parts.
            if (params.path("metadata") instanceof ObjectNode metadata) metadata.remove(KEY);
            JsonNode message = params.path("message");
            if (message.path("metadata") instanceof ObjectNode metadata) metadata.remove(KEY);
            if (!(message.path("parts") instanceof ArrayNode parts)) return JSON.writeValueAsString(root);
            ArrayNode files = JSON.createArrayNode();
            for (int index = 0; index < parts.size(); index++) {
                JsonNode part = parts.get(index);
                if (part.has("url")) throw invalid("不读取远程附件 URL，请发送内联文件。");
                if (!part.has("raw")) continue;
                if (message.path("metadata").path("_agentscope_hitl_operation").asText().equals("resume"))
                    throw invalid("计划确认续跑不能同时添加附件。");
                if (!part.path("raw").isTextual() || part.path("raw").asText().length() > 4 * ((QiqiA2aAttachments.MAX_BYTES + 2) / 3)
                        || !part.path("filename").isTextual() || part.path("filename").asText().length() > 120
                        || !QiqiA2aAttachments.INPUT_MODES.subList(1, QiqiA2aAttachments.INPUT_MODES.size()).contains(part.path("mediaType").asText())
                        || files.size() >= QiqiA2aAttachments.MAX_FILES || part.has("text") || part.has("data"))
                    throw invalid("仅支持每轮 2 个、每个不超过 2 MB 的内联 CSV、XLSX、XLS 文件。");
                files.addObject().put("filename", part.path("filename").asText())
                        .put("mediaType", part.path("mediaType").asText()).put("raw", part.path("raw").asText());
                // Do not let raw bytes become model text or task-history metadata.
                parts.set(index, JSON.createObjectNode().put("text", "[本轮上传的数据文件待权限校验后读取]"));
            }
            if (!files.isEmpty()) {
                ObjectNode metadata = params.path("metadata") instanceof ObjectNode existing ? existing : params.putObject("metadata");
                metadata.set(KEY, files);
            }
            return JSON.writeValueAsString(root);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            // Let the SDK generate its standard JSON-RPC parse error.
            return body;
        }
    }

    static List<Msg> restore(List<Msg> messages, AgentRequestOptions options) {
        Object raw = options.getMetadata() == null ? null : options.getMetadata().get(KEY);
        if (raw == null) return messages;
        if (!(raw instanceof List<?> files) || files.size() > QiqiA2aAttachments.MAX_FILES)
            throw new IllegalArgumentException("Invalid inline file envelope");
        List<Msg> result = new ArrayList<>(messages);
        for (Object value : files) {
            if (!(value instanceof Map<?, ?> file) || !(file.get("filename") instanceof String name)
                    || !(file.get("mediaType") instanceof String mime) || !(file.get("raw") instanceof String bytes))
                throw new IllegalArgumentException("Invalid inline file envelope");
            result.add(new UserMessage(DataBlock.builder().name(name).source(new Base64Source(mime, bytes)).build()));
        }
        return result;
    }
    private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
