package dev.qiqi.dataagent.a2a;

import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aPlanPromptTest {
    @Test void promptGroupsApprovalDetailsWithoutFlatteningThemIntoSemicolons() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan").input(Map.of(
                "title", "部门排名", "metrics", List.of("订单量"), "dimensions", List.of("部门"),
                "timeRange", "全部日期", "tables", List.of("sales_order"), "assumptions", List.of("取消订单不计入"),
                "outputs", List.of("排名表", "图表"),
                "sections", List.of(Map.of("title", "订单量", "items", List.of("取消订单不计入", "空部门单独分组"))),
                "deliverables", List.of(Map.of("title", "排名表", "detail", "含 queryId 证据")))).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call))).getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("取消订单不计入", "空部门单独分组", "全部日期", "queryId", "图表")
                .doesNotContain("章节", "要点", "交付 1");
        assertThat(prompt).contains("\n\n", "统计约定：\n- 取消订单不计入", "交付内容：\n- 排名表");
        assertThat(prompt.split("取消订单不计入", -1)).hasSize(3);
        assertThat(prompt.length()).isLessThan(300);
    }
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
    @Test void keepsOutputDetailsWithTheirTitleAndDoesNotRepeatTheTitleAsAnotherDelivery() {
        var call = ToolUseBlock.builder().id("plan").name("submit_analysis_plan").input(Map.of(
                "title", "月收入对比", "timeRange", "[2026-01-01, 2026-03-01)",
                "metrics", List.of("收入", "增长率"), "tables", List.of("sales_order"),
                "assumptions", List.of("仅已付款订单", "一月收入为零时增长率不可计算"),
                "outputs", List.of("收入对比表", "收入对比表"),
                "sections", List.of(Map.of("title", "按部门比较", "items", List.of("仅已付款订单", "核对实际状态取值"))),
                "deliverables", List.of(Map.of("title", "收入对比表", "detail", "列出收入、增量和增长率")))).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call)))
                .getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("时间范围：\\[2026-01-01, 2026-03-01)\n\n",
                "分析指标：\n- 收入\n- 增长率\n\n",
                "交付内容：\n- 收入对比表：列出收入、增量和增长率",
                "执行步骤 · 按部门比较：\n- 仅已付款订单\n- 核对实际状态取值", "一月收入为零时增长率不可计算");
        assertThat(prompt.split("收入对比表", -1)).hasSize(2);
        assertThat(prompt.split("仅已付款订单", -1)).hasSize(3);
    }
    @Test void doesNotDeduplicateIdenticalActionsAcrossDifferentMetricSections() {
        var order = Map.of("title", "订单量", "items", List.of("按月比较", "按月比较"));
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan").input(Map.of(
                "title", "月度比较", "metrics", List.of("订单量", "收入"),
                "sections", List.of(order, Map.of("title", "收入", "items", List.of("按月比较")), order))).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call)))
                .getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("执行步骤 · 订单量：\n- 按月比较", "执行步骤 · 收入：\n- 按月比较");
        assertThat(prompt.split("按月比较", -1)).hasSize(3);
    }
    @Test void onlyProjectsKnownPublicFieldsAndRemovesInvisibleControlCharacters() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan").input(Map.of(
                "title", "公开\u202E\u0000标题", "secret", "hidden-secret", "originalSql", "hidden-sql")).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call))).getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("公开", "标题", "未指定").doesNotContain("hidden-secret", "hidden-sql", "\u202E", "\u0000");
    }
    @Test void rendersMarkdownInsidePlanFieldsAsLiteralApprovalText() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan").input(Map.of(
                "title", "![说明](https://example.com/pixel)",
                "assumptions", List.of("~~取消订单不计入~~", "<b>口径</b>", "**税前**与`税后`"))).build();
        String prompt = QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call)))
                .getToolCalls().getFirst().getContent();
        assertThat(prompt).contains("!\\[说明\\](https://example.com/pixel)", "\\~\\~取消订单不计入\\~\\~",
                "&lt;b&gt;口径&lt;/b&gt;", "\\*\\*税前\\*\\*与\\`税后\\`")
                .doesNotContain("![说明]", "~~取消订单", "<b>");
    }
    @Test void refusesOversizedPlanInsteadOfSilentlyTruncatingApprovalDetails() {
        var call = ToolUseBlock.builder().id("p").name("submit_analysis_plan")
                .input(Map.of("title", "x".repeat(QiqiA2aPlanPrompt.MAX_PROMPT_CHARS + 1))).build();
        assertThatThrownBy(() -> QiqiA2aPlanPrompt.project(new RequireUserConfirmEvent("r", List.of(call))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("计划过长");
    }
}
