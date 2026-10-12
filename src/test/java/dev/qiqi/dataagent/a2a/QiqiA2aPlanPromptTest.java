package dev.qiqi.dataagent.a2a;

import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aPlanPromptTest {
    @Test void preservesConfirmationIdentityInputsAndUnrelatedTools() {
        var other = ToolUseBlock.builder().id("other").name("other").input(Map.of("x", 1)).content("original").build();
        var plan = ToolUseBlock.builder().id("plan").name("submit_analysis_plan").input(Map.of(
                "title", "分析", "metrics", List.of("收入"), "dimensions", List.of("地区"), "timeRange", "上月",
                "tables", List.of("sales"), "assumptions", List.of("退款不计入"), "outputs", List.of("chart"),
                "sections", List.of(Map.of("title", "趋势", "items", List.of("按周比较"))),
                "deliverables", List.of(Map.of("title", "图表", "detail", "折线图")))).build();
        var source = new RequireUserConfirmEvent("event", "now", "reply", List.of(plan, other));
        source.withSource("agent").withMetadata(Map.of("task", "t1"));
        var result = QiqiA2aPlanPrompt.project(source);
        assertThat(result.getId()).isEqualTo(source.getId());
        assertThat(result.getCreatedAt()).isEqualTo(source.getCreatedAt());
        assertThat(result.getReplyId()).isEqualTo(source.getReplyId());
        assertThat(result.getSource()).isEqualTo(source.getSource());
        assertThat(result.getMetadata()).isEqualTo(source.getMetadata());
        assertThat(result.getToolCalls().get(1)).isSameAs(other);
        assertThat(result.getToolCalls().getFirst().getInput()).isEqualTo(plan.getInput());
        assertThat(result.getToolCalls().getFirst().getContent()).contains("地区", "上月", "sales", "退款不计入", "chart", "趋势", "按周比较", "图表", "折线图");
        assertThat(plan.getContent()).isNull();
    }
    @Test void onlyProjectsKnownPublicFieldsAndRemovesInvisibleControlCharacters() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan").input(Map.of(
                "title", "公开\u202E\u0000标题", "secret", "hidden-secret", "originalSql", "hidden-sql")).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call))).getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("公开", "标题", "未指定").doesNotContain("hidden-secret", "hidden-sql", "\u202E", "\u0000");
    }
    @Test void refusesOversizedPlanInsteadOfSilentlyTruncatingApprovalDetails() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan")
                .input(Map.of("title", "x".repeat(QiqiA2aPlanPrompt.MAX_PROMPT_CHARS + 1))).build();
        assertThatThrownBy(() -> QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("计划过长");
    }
}
