package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** SDK 2.0.1 drops ordinary DataBlocks; publish server-produced charts after SDK authentication/task checks. */
final class QiqiA2aA2uiBridge {
    static final String MEDIA_TYPE = "application/a2ui+json";
    static final String MARKER = "_qiqi_internal_a2ui";
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final byte[] SIGNING_KEY = new byte[32];
    static { new SecureRandom().nextBytes(SIGNING_KEY); }

    static Map<String, Object> metadata(Map<String, Object> payload) {
        String encoded = QiqiA2aChartA2ui.encode(payload);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > QiqiA2aChartA2ui.MAX_BYTES)
            throw new IllegalArgumentException("A2UI payload exceeds 64 KiB");
        // Keep JSON as a string internally so protobuf Struct does not round chart numbers through double.
        return Map.of(MARKER, Map.of("payload", encoded, "proof", HexFormat.of().formatHex(sign(encoded))));
    }

    static String inbound(String wire) { return transform(wire, false); }
    static String outbound(String wire) { return transform(wire, true); }

    private static String transform(String wire, boolean outbound) {
        try {
            JsonNode root = JSON.readTree(wire);
            if (root == null) return wire;
            if (outbound && !root.has("error")) {
                JsonNode result = root.path("result"), update = result.path("artifactUpdate");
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

    private static void task(JsonNode task) throws JsonProcessingException {
        if (!task.path("status").path("state").asText().equals("TASK_STATE_COMPLETED")) return;
        for (JsonNode artifact : task.path("artifacts")) if (attach(artifact)) return;
        JsonNode history = task.path("history");
        for (int i = history.size() - 1; i >= 0; i--)
            if (history.get(i).path("role").asText().equals("ROLE_AGENT") && attach(history.get(i))) return;
        if (task.path("status").path("message").path("role").asText().equals("ROLE_AGENT"))
            attach(task.path("status").path("message"));
    }

    private static boolean attach(JsonNode entity) throws JsonProcessingException {
        if (!(entity.path("parts") instanceof ArrayNode parts)) return false;
        JsonNode marker = marker(entity, parts);
        String encoded = marker.path("payload").asText(), proof = marker.path("proof").asText();
        if (encoded.isBlank() || encoded.getBytes(StandardCharsets.UTF_8).length > QiqiA2aChartA2ui.MAX_BYTES
                || proof.length() != 64 || !verified(encoded, proof)) return false;
        JsonNode payload = JSON.readTree(encoded);
        if (payload == null || !payload.isObject() || !payload.path("a2ui_operations").isArray()
                || payload.path("a2ui_operations").isEmpty()) return false;
        for (JsonNode part : parts) if (part.path("mediaType").asText().equals(MEDIA_TYPE)) return true;
        parts.addObject().put("mediaType", MEDIA_TYPE).set("data", payload);
        return true;
    }

    private static JsonNode marker(JsonNode entity, ArrayNode parts) {
        JsonNode direct = entity.path("metadata").path(MARKER);
        if (direct.isObject()) return direct;
        var sources = new HashSet<String>();
        for (JsonNode part : parts) if (part.has("text")) sources.add(part.path("metadata").path("_agentscope_msg_id").asText());
        if (sources.size() != 1 || sources.contains("")) return direct;
        return entity.path("metadata").path(sources.iterator().next()).path(MARKER);
    }
    private static boolean verified(String payload, String proof) {
        try { return MessageDigest.isEqual(sign(payload), HexFormat.of().parseHex(proof)); }
        catch (IllegalArgumentException error) { return false; }
    }
    private static byte[] sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SIGNING_KEY, "HmacSHA256"));
            mac.update((MEDIA_TYPE + "\n").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) { throw new IllegalStateException("Unable to mark A2UI chart", error); }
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
