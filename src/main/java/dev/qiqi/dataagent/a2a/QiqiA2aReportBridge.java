package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** SDK 2.0.1 drops ordinary DataBlocks. Add only server-signed, already-public reports after SDK authorization. */
final class QiqiA2aReportBridge {
    static final String MARKER = "_qiqi_report_v1";
    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final String TOO_LARGE = "报告超过 2 MiB，未生成下载文件；完整结果仍保留在本条回答中。";
    private static final ObjectMapper JSON = new ObjectMapper();
    // Internal proof only; never a download credential. A restart invalidates old proofs safely.
    private static final byte[] SIGNING_KEY = new byte[32];
    static { new SecureRandom().nextBytes(SIGNING_KEY); }

    static Map<String, Object> metadata(String markdown) {
        return Map.of(MARKER, HexFormat.of().formatHex(sign(markdown)));
    }

    static String inbound(String wire) {
        try {
            JsonNode root = JSON.readTree(wire);
            if (root == null) return wire;
            stripMarkers(root);
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException error) { return wire; }
    }

    static String outbound(String wire) {
        try {
            JsonNode root = JSON.readTree(wire);
            if (root == null) return wire;
            JsonNode result = root.path("result");
            if (!root.has("error")) {
                JsonNode update = result.path("artifactUpdate");
                if (update.path("lastChunk").asBoolean() && !update.path("append").asBoolean())
                    attach(update.path("artifact"));
                if (result.has("task")) task(result.path("task"));
                else if (result.has("status") && result.has("id")) task(result);
                if (result.path("message").path("role").asText().equals("ROLE_AGENT")) attach(result.path("message"));
                if (result.path("role").asText().equals("ROLE_AGENT")) attach(result);
            }
            stripMarkers(root);
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException error) { return wire; }
    }

    private static void task(JsonNode task) {
        if (!task.path("status").path("state").asText().equals("TASK_STATE_COMPLETED")) return;
        for (JsonNode artifact : task.path("artifacts")) if (attach(artifact)) return;
        // Blocking SDK results can be stored as an agent message rather than an artifact.
        JsonNode history = task.path("history");
        for (int i = history.size() - 1; i >= 0; i--)
            if (history.get(i).path("role").asText().equals("ROLE_AGENT") && attach(history.get(i))) return;
        if (task.path("status").path("message").path("role").asText().equals("ROLE_AGENT"))
            attach(task.path("status").path("message"));
    }

    private static boolean attach(JsonNode entity) {
        if (!(entity.path("parts") instanceof ArrayNode parts)) return false;
        String marker = marker(entity, parts);
        if (marker.length() != 64) return false;
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) if (part.path("text").isTextual()) text.append(part.path("text").asText());
        String markdown = text.toString();
        if (markdown.isBlank() || !verified(markdown, marker)) return false;
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            for (JsonNode part : parts) if (part instanceof ObjectNode object && part.path("text").isTextual()) {
                object.put("text", part.path("text").asText() + "\n\n" + TOO_LARGE);
                break;
            }
            return false;
        }
        for (JsonNode part : parts) if (part.has("raw") || part.has("url")) return false;
        parts.addObject().put("raw", Base64.getEncoder().encodeToString(bytes))
                .put("filename", "qiqi-report.md").put("mediaType", "text/markdown");
        return true;
    }

    private static String marker(JsonNode entity, ArrayNode parts) {
        String direct = entity.path("metadata").path(MARKER).asText();
        if (!direct.isBlank()) return direct;
        // SDK blocking Message metadata is keyed by the original Msg id, not flattened like Artifact metadata.
        var sources = new java.util.HashSet<String>();
        for (JsonNode part : parts) if (part.has("text")) sources.add(part.path("metadata").path("_agentscope_msg_id").asText());
        if (sources.size() != 1 || sources.contains("")) return "";
        return entity.path("metadata").path(sources.iterator().next()).path(MARKER).asText();
    }

    private static boolean verified(String markdown, String proof) {
        try { return MessageDigest.isEqual(sign(markdown), HexFormat.of().parseHex(proof)); }
        catch (IllegalArgumentException error) { return false; }
    }
    private static byte[] sign(String markdown) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SIGNING_KEY, "HmacSHA256"));
            mac.update("qiqi-report.md\ntext/markdown\n".getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(markdown.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) { throw new IllegalStateException("Unable to mark analysis report", error); }
    }
    private static void stripMarkers(JsonNode root) {
        var pending = new ArrayDeque<JsonNode>();
        pending.add(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.removeFirst();
            if (node instanceof ObjectNode object) object.remove(MARKER);
            if (node.isContainerNode()) node.forEach(pending::addLast);
        }
    }
}
