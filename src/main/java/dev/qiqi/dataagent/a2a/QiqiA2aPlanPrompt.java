package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.plan.AnalysisPlan;
import dev.qiqi.dataagent.plan.SubmitAnalysisPlanTool;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;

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
        StringBuilder text = new StringBuilder("分析计划待确认。请核对后选择同意或拒绝；执行仍受数据权限限制。\n");
        field(text, "主题", plan.title());
        field(text, "指标", items(plan.metrics()));
        field(text, "维度", items(plan.dimensions()));
        field(text, "时间范围", plan.timeRange());
        field(text, "数据表", items(plan.tables()));
        field(text, "假设", items(plan.assumptions()));
        field(text, "输出类型", items(plan.outputs()));
        int index = 1;
        for (var section : plan.sections()) {
            field(text, "章节 " + index++, section.title());
            for (String item : section.items()) field(text, "  要点", item);
        }
        index = 1;
        for (var output : plan.deliverables()) {
            field(text, "交付 " + index++, output.title());
            field(text, "  内容", output.detail());
        }
        // Never hide part of a plan behind an approving confirmation button.
        if (text.length() > MAX_PROMPT_CHARS)
            throw new IllegalArgumentException("分析计划过长，请缩短后重新提交确认。");
        return ToolUseBlock.builder().id(call.getId()).name(call.getName()).input(call.getInput())
                .content(text.toString().strip()).metadata(call.getMetadata()).state(call.getState()).build();
    }

    private static String items(List<String> values) { return String.join("、", values); }
    private static void field(StringBuilder text, String label, String value) {
        // FSB currently renders its card as plain React text. Keep labels visible even
        // when CSS collapses line breaks; do not insert raw JSON, HTML, or unknown tool fields.
        String visible = value.replaceAll("[\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]", " ").strip();
        text.append(label).append("：").append(visible.isBlank() ? "未指定" : visible).append("；\n");
    }
}
