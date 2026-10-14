package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.a2a.server.auth.A2aAuthException;
import io.agentscope.core.a2a.server.auth.A2aAuthentication;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.*;

/** Single-server authorization boundary around SDK methods which do not check task ownership.
 * The registry intentionally has the same process lifetime as the SDK's in-memory task store.
 * Expired/unknown tasks fail closed; identity and conversation namespaces remain stable across restarts.
 */
final class QiqiA2aTaskAccess {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONTEXT_PREFIX = "q1.";
    private static final Duration TTL = Duration.ofHours(24);
    private static final int MAX_TASKS = 10_000;
    private static final Set<String> SEND = Set.of("SendMessage", "SendStreamingMessage");
    private static final Set<String> TASK = Set.of("GetTask", "CancelTask", "SubscribeToTask");
    private final Map<String, Ownership> tasks = new HashMap<>();
    private final Clock clock;
    QiqiA2aTaskAccess() { this(Clock.systemUTC()); }
    QiqiA2aTaskAccess(Clock clock) { this.clock = clock; }

    Admission admit(String wire, A2aAuthentication auth) {
        String owner = owner(auth);
        ObjectNode root = object(read(wire));
        String method = root.path("method").asText();
        ObjectNode params = root.path("params") instanceof ObjectNode p ? p : JSON.createObjectNode();
        if (SEND.contains(method)) {
            ObjectNode message = object(params.path("message"));
            alias(message, "taskId", "task_id");
            alias(message, "contextId", "context_id");
            alias(message, "referenceTaskIds", "reference_task_ids");
            JsonNode config = params.path("configuration");
            if (config.has("taskPushNotificationConfig") || config.has("task_push_notification_config")
                    || config.has("pushNotificationConfig") || config.has("push_notification_config"))
                throw unsupported(); // No outbound callback channel is enabled by this integration.
            String task = optionalId(message, "taskId");
            String suppliedContext = optionalId(message, "contextId");
            if ((resume(params.path("metadata")) || resume(message.path("metadata")))
                    && (task == null || suppliedContext == null)) throw missing();
            Ownership previous = task == null ? null : require(task, owner);
            String context = suppliedContext == null
                    ? previous == null ? context(owner, UUID.randomUUID().toString()) : previous.context()
                    : context(owner, suppliedContext);
            if (previous != null && !previous.context().equals(context)) throw missing();
            if (message.has("referenceTaskIds")) {
                JsonNode references = message.path("referenceTaskIds");
                if (!references.isArray() || references.size() > 100) throw invalid();
                for (JsonNode reference : references) {
                    if (!reference.isTextual()) throw invalid();
                    require(reference.asText(), owner);
                }
            }
            message.put("contextId", context);
            return new Admission(write(root), owner, context, task, true);
        }
        if (TASK.contains(method)) {
            String task = optionalId(params, "id");
            if (task == null) throw missing();
            Ownership previous = require(task, owner);
            return new Admission(wire, owner, previous.context(), task, false);
        }
        if (method.equals("GetExtendedAgentCard")) return new Admission(wire, owner, null, null, false);
        // ListTasks cannot be safely filtered after SDK pagination. Push APIs and future methods
        // are also denied instead of accidentally exposing another user's task or callback config.
        throw unsupported();
    }

    String observe(Admission admission, String wire) {
        JsonNode root = read(wire);
        if (root.has("error")) return wire;
        JsonNode result = root.path("result");
        if (result.has("task")) register(admission, result.path("task"), "id");
        else if (result.has("artifactUpdate")) register(admission, result.path("artifactUpdate"), "taskId");
        else if (result.has("statusUpdate")) register(admission, result.path("statusUpdate"), "taskId");
        else if (result.has("status") && result.has("id")) register(admission, result, "id");
        // A synchronous SDK Message is stateless: do not invent a Task ownership entry for it.
        return wire;
    }

    private synchronized void register(Admission admission, JsonNode result, String idField) {
        String task = result.path(idField).asText("");
        String context = result.path("contextId").asText("");
        if (task.isBlank() || task.length() > 512 || admission.context() == null
                || !admission.context().equals(context)
                || admission.task() != null && !admission.task().equals(task)) throw missing();
        purge();
        Ownership existing = tasks.get(task);
        if (existing != null) {
            if (!existing.owner().equals(admission.owner()) || !existing.context().equals(context)) throw missing();
            return;
        }
        // Only a new message that actually received a server task may establish ownership.
        // Get/Cancel/Subscribe and a resumed old task can never recreate an expired registration.
        if (!admission.send() || admission.task() != null) throw missing();
        if (tasks.size() >= MAX_TASKS) throw new A2aAuthException(503, "TASK_ACCESS_CAPACITY");
        tasks.put(task, new Ownership(admission.owner(), context, clock.millis() + TTL.toMillis()));
    }
    private synchronized Ownership require(String task, String owner) {
        purge();
        Ownership previous = tasks.get(task);
        if (previous == null || !previous.owner().equals(owner)) throw missing();
        return previous;
    }
    private void purge() { tasks.values().removeIf(value -> value.expiresAt() <= clock.millis()); }

    private static String owner(A2aAuthentication auth) {
        if (auth == null || !auth.isDelegated() || auth.getPrincipal() == null
                || !auth.getPrincipal().isAuthenticated() || auth.getPrincipal().getUsername() == null
                || auth.getPrincipal().getUsername().isBlank() || auth.getUserId() == null || auth.getUserId().isBlank())
            throw new A2aAuthException(401, "TRUSTED_IDENTITY_REQUIRED");
        // JSON encoding avoids concatenation collisions. Both values originate from the resolver,
        // never from request metadata; local admin rights do not grant another user's task access.
        return write(JSON.valueToTree(List.of(auth.getPrincipal().getUsername(), auth.getUserId())));
    }
    private static String context(String owner, String supplied) {
        String prefix = CONTEXT_PREFIX + digest(owner) + ".";
        if (supplied.startsWith(CONTEXT_PREFIX)) {
            if (!supplied.matches("q1\\.[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{22}") || !supplied.startsWith(prefix)) throw missing();
            return supplied;
        }
        return prefix + digest(supplied);
    }
    private static String digest(String text) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), 16)); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    private static boolean resume(JsonNode metadata) {
        return metadata.has("_agentscope_resume_token") || metadata.has("_agentscope_handoff_id")
                || metadata.path("_agentscope_hitl_operation").asText().equals("resume")
                || metadata.has("_confirm_results");
    }
    private static String optionalId(JsonNode node, String key) {
        if (!node.has(key) || node.path(key).isNull()) return null;
        JsonNode value = node.path(key);
        if (!value.isTextual() || value.asText().length() > 512 || value.asText().chars().anyMatch(Character::isISOControl)) throw invalid();
        return value.asText().isBlank() ? null : value.asText();
    }
    private static void alias(ObjectNode node, String canonical, String alias) {
        if (!node.has(alias)) return;
        if (node.has(canonical)) throw invalid();
        node.set(canonical, node.remove(alias));
    }
    private static ObjectNode object(JsonNode value) { if (value instanceof ObjectNode node) return node; throw invalid(); }
    private static JsonNode read(String wire) {
        try { JsonNode value = JSON.readTree(wire); if (value == null) throw invalid(); return value; }
        catch (JsonProcessingException error) { throw invalid(); }
    }
    private static String write(JsonNode value) {
        try { return JSON.writeValueAsString(value); } catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }
    private static Rejected missing() { return new Rejected(-32001, "Task not found"); }
    private static Rejected unsupported() { return new Rejected(-32004, "Operation is not supported by Qiqi"); }
    private static Rejected invalid() { return new Rejected(-32602, "Invalid task or context parameters"); }
    static String rejection(String wire, Rejected rejected) {
        ObjectNode result = JSON.createObjectNode().put("jsonrpc", "2.0");
        result.set("id", read(wire).path("id"));
        result.putObject("error").put("code", rejected.code).put("message", rejected.getMessage());
        return write(result);
    }
    static final class Rejected extends RuntimeException {
        final int code;
        Rejected(int code, String message) { super(message); this.code = code; }
    }
    record Admission(String wire, String owner, String context, String task, boolean send) {}
    private record Ownership(String owner, String context, long expiresAt) {}
}
