package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.plan.AnalysisPlan;
import dev.qiqi.dataagent.plan.SubmitAnalysisPlanTool;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ToolUseBlock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Present the public plan using the existing SDK confirmation prompt, not a custom FSB widget. */
final class QiqiA2aPlanPrompt {
    static final int MAX_PROMPT_CHARS = 32768;

    static RequireUserConfirmEvent project(RequireUserConfirmEvent event) {
        var projected = new RequireUserConfirmEvent(event.getId(), event.getCreatedAt(), event.getReplyId(),
                event.getToolCalls().stream().map(QiqiA2aPlanPrompt::describe).toList());
        projected.withSource(event.getSource()).withMetadata(event.getMetadata());
        return projected;
    }

    private static ToolUseBlock describe(ToolUseBlock call) {
        if (!SubmitAnalysisPlanTool.NAME.equals(call.getName())) return call;
        var plan = AnalysisPlan.fromInput(call.getInput());
        List<String> publicValues = new ArrayList<>(List.of(plan.title(), plan.timeRange()));
        for (var values : List.of(plan.metrics(), plan.dimensions(), plan.tables(), plan.assumptions(), plan.outputs()))
            publicValues.addAll(values);
        for (var section : plan.sections()) { publicValues.add(section.title()); publicValues.addAll(section.items()); }
        for (var output : plan.deliverables()) { publicValues.add(output.title()); publicValues.add(output.detail()); }
        if (publicValues.stream().mapToLong(String::length).sum() > MAX_PROMPT_CHARS)
            throw new IllegalArgumentException("分析计划过长，请缩短后重新提交确认。");
        StringBuilder text = new StringBuilder();
        field(text, "分析主题", plan.title());
        field(text, "时间范围", plan.timeRange());
        bullets(text, "分析指标", plan.metrics());
        bullets(text, "拆分维度", plan.dimensions());
        bullets(text, "使用数据", plan.tables());
        bullets(text, "统计约定", plan.assumptions());
        // Merge matching output titles, but never discard a unique approval condition.
        var outputs = new LinkedHashMap<String, LinkedHashSet<String>>();
        for (String output : plan.outputs()) outputs.computeIfAbsent(value(output), ignored -> new LinkedHashSet<>());
        for (var output : plan.deliverables()) {
            var details = outputs.computeIfAbsent(value(output.title()), ignored -> new LinkedHashSet<>());
            String detail = QiqiA2aMarkdown.plain(output.detail());
            if (!detail.isBlank() && !detail.equals(value(output.title()))) details.add(detail);
        }
        List<String> deliverables = new ArrayList<>();
        outputs.forEach((title, details) ->
                deliverables.add(title + (details.isEmpty() ? "" : "：" + String.join("；", details))));
        bullets(text, "交付内容", deliverables);
        Set<AnalysisPlan.Section> sections = new LinkedHashSet<>();
        for (var section : plan.sections()) {
            var visible = new AnalysisPlan.Section(value(section.title()), unique(section.items()));
            // Equal wording under another metric is a different action, not a duplicate.
            if (!sections.add(visible)) continue;
            if (visible.items().isEmpty()) field(text, "执行步骤", visible.title());
            else bullets(text, "执行步骤 · " + visible.title(), visible.items());
        }
        text.append("请确认执行；数据权限仍然生效。");
        // Never hide part of a plan behind an approving confirmation button.
        if (text.length() > MAX_PROMPT_CHARS)
            throw new IllegalArgumentException("分析计划过长，请缩短后重新提交确认。");
        return ToolUseBlock.builder().id(call.getId()).name(call.getName()).input(call.getInput())
                .content(text.toString().strip()).metadata(call.getMetadata()).state(call.getState()).build();
    }

    private static String value(String raw) {
        String visible = QiqiA2aMarkdown.plain(raw);
        return visible.isBlank() ? "未指定" : visible;
    }
    private static List<String> unique(List<String> values) {
        var visible = new LinkedHashSet<String>();
        for (String raw : values) {
            String item = QiqiA2aMarkdown.plain(raw);
            if (!item.isBlank()) visible.add(item);
        }
        return List.copyOf(visible);
    }
    private static void field(StringBuilder text, String label, String raw) {
        String visible = value(raw);
        text.append(literal(label)).append("：").append(literal(visible)).append("\n\n");
    }
    private static void bullets(StringBuilder text, String label, List<String> raw) {
        var values = unique(raw);
        if (values.isEmpty()) return;
        // Capable clients render this existing prompt as Markdown; plain-text clients keep readable lists.
        text.append(literal(label)).append("：\n");
        for (String item : values) text.append("- ").append(literal(item)).append('\n');
        text.append('\n');
    }
    private static String literal(String value) {
        // Only this presenter creates layout; plan fields cannot inject images or strike out approval conditions.
        return QiqiA2aMarkdown.inline(value).replace("~", "\\~");
    }
}
