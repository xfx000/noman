package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import java.util.*;

/** A bounded display-only projection. Never copies raw arguments, outputs, arbitrary metadata or reasoning. */
final class QiqiA2aPublicToolEvents {
    static final String RESULT_STATE = "_agentscope_tool_result_state";
    private static final int MAX_CALLS = 128;
    private static final Set<String> CHART_TYPES = Set.of("bar", "horizontal_bar", "line", "pie");
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Call> calls = new LinkedHashMap<>();

    List<AgentEvent> accept(AgentEvent raw) {
        if (raw instanceof ToolCallStartEvent start) {
            call(start.getReplyId(), start.getToolCallId(), start.getToolCallName());
            return List.of();
        }
        if (raw instanceof ToolCallEndEvent end)
            return announce(call(end.getReplyId(), end.getToolCallId(), end.getToolCallName()));
        if (raw instanceof ToolResultStartEvent start)
            return announce(call(start.getReplyId(), start.getToolCallId(), start.getToolCallName()));
        if (!(raw instanceof ToolResultEndEvent end)) return List.of();
        Call call = call(end.getReplyId(), end.getToolCallId(), end.getToolCallName());
        if (call == null || call.terminal()) return List.of();
        String summary = summary(call.name, end.getState(), end.getMetadata());
        if (call.received && call.state == end.getState() && summary.equals(call.result)) return List.of();
        List<AgentEvent> output = new ArrayList<>(announce(call));
        call.received = true;
        call.state = end.getState();
        call.result = summary;
        // SDK buffers these events and emits one native tool_result DataPart at End.
        output.add(new ToolResultStartEvent(call.replyId, call.id, call.name));
        output.add(new ToolResultTextDeltaEvent(call.replyId, call.id, call.name, summary));
        output.add(new ToolResultEndEvent(call.replyId, call.id, call.name, call.state));
        return List.copyOf(output);
    }

    List<ContentBlock> snapshot() {
        List<ContentBlock> result = new ArrayList<>();
        for (Call call : calls.values()) {
            if (!call.announced) continue;
            result.add(ToolUseBlock.builder().id(call.id).name(call.name).input(call.input()).build());
            if (call.received) {
                // SDK 2.0.1's final ToolResultBlock parser ignores state; the native metadata key is required.
                Map<String, Object> metadata = call.state == null ? Map.of() : Map.of(RESULT_STATE, call.state.getValue());
                result.add(new ToolResultBlock(call.id, call.name,
                        List.of(TextBlock.builder().text(call.result).build()), metadata, call.state));
            }
        }
        return List.copyOf(result);
    }

    private Call call(String replyId, String id, String name) {
        if (id == null || id.isBlank() || id.length() > 200 || name == null
                || !name.matches("[A-Za-z_][A-Za-z0-9_.:-]{0,99}")) return null;
        Call existing = calls.get(id);
        // A reused ID with another tool name must not corrupt or overwrite the first tool's display state.
        if (existing != null) return existing.name.equals(name) ? existing : null;
        if (calls.size() >= MAX_CALLS) return null;
        Call next = new Call(replyId, id, name);
        calls.put(id, next);
        return next;
    }

    private List<AgentEvent> announce(Call call) {
        if (call == null || call.announced) return List.of();
        call.announced = true;
        String input;
        try { input = json.writeValueAsString(call.input()); }
        catch (Exception error) { throw new IllegalStateException("Unable to encode public tool summary"); }
        return List.of(new ToolCallStartEvent(call.replyId, call.id, call.name),
                new ToolCallDeltaEvent(call.replyId, call.id, call.name, input),
                new ToolCallEndEvent(call.replyId, call.id, call.name));
    }

    private static String summary(String name, ToolResultState state, Map<String, Object> metadata) {
        String suffix = state == null ? "已返回结果，状态未提供。" : switch (state) {
            case SUCCESS -> "已完成。";
            case ERROR -> "未成功。";
            case INTERRUPTED -> "已中断。";
            case DENIED -> "未获批准。";
            case RUNNING -> "仍在执行。";
        };
        StringBuilder result = new StringBuilder(label(name)).append(suffix);
        if (state != ToolResultState.SUCCESS || metadata == null) return result.toString();
        if (Set.of("execute_sql", "analyze_file").contains(name)) {
            Object evidence = metadata.get("evidence");
            appendId(result, field(evidence, "queryId"));
            Object count = field(evidence, "rowCount");
            if (count instanceof Byte || count instanceof Short || count instanceof Integer || count instanceof Long) {
                long rows = ((Number) count).longValue();
                if (rows >= 0) result.append(" 结果行数：").append(rows).append('。');
            }
        }
        if (name.equals("generate_chart")) {
            Object chart = metadata.get("chart");
            Object id = chart instanceof ChartArtifact artifact ? artifact.queryId() : field(chart, "queryId");
            Object type = chart instanceof ChartArtifact artifact ? artifact.type() : field(chart, "type");
            appendId(result, id);
            if (type instanceof String value && CHART_TYPES.contains(value)) result.append(" 图表类型：").append(value).append('。');
        }
        return result.toString();
    }

    private static Object field(Object value, String key) {
        if (value instanceof Map<?, ?> map) return map.get(key);
        if (value instanceof JsonNode node) {
            JsonNode item = node.path(key);
            if (item.isTextual()) return item.textValue();
            if (item.isIntegralNumber() && item.canConvertToLong()) return item.longValue();
        }
        return null;
    }
    private static void appendId(StringBuilder result, Object id) {
        if (id instanceof String value && value.matches("[A-Za-z0-9_.:-]{1,128}"))
            result.append(" 查询证据：").append(value).append('。');
    }
    private static String label(String name) {
        return switch (name) {
            case "inspect_schema", "describe_table" -> "读取表结构";
            case "list_tables" -> "查看业务数据表";
            case "execute_sql" -> "执行只读查询";
            case "validate_sql" -> "校验查询";
            case "generate_chart" -> "生成数据图表";
            case "analyze_file" -> "分析上传文件";
            case "record_analysis_plan", "submit_analysis_plan" -> "记录分析计划";
            case "todo_write", "todoWrite" -> "更新分析进度";
            case "web_search" -> "搜索公开资料";
            case "current_time" -> "确认当前时间";
            case "reset_equipped_tools" -> "加载分析工具";
            case "read_skill", "load_skill" -> "读取分析指引";
            default -> "执行工具";
        };
    }
    private static final class Call {
        final String replyId, id, name;
        boolean announced, received;
        ToolResultState state;
        String result;
        Call(String replyId, String id, String name) { this.replyId = replyId; this.id = id; this.name = name; }
        Map<String, Object> input() { return Map.of("operation", label(name)); }
        boolean terminal() { return received && state != null && state != ToolResultState.RUNNING; }
    }
}
