package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.agent.DataAgentFactory;
import dev.qiqi.dataagent.chart.ChartArtifactStore;
import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.plan.AnalysisMode;
import dev.qiqi.dataagent.web.AgentEventMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in only: real configured model + local MCP, isolated synthetic H2 data; no FSB/WAT/Nacos. */
@ActiveProfiles("local")
@SpringBootTest(properties = {
        "qiqi.chart.enabled=true", "qiqi.chart.mcp-url=${QIQI_CHART_TEST_URL:http://localhost:3033/mcp}",
        "qiqi.storage.directory=target/model-chart-integration/workspace",
        "qiqi.a2a.enabled=false", "qiqi.a2a.nacos.enabled=false", "qiqi.langfuse.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:model_chart_smoke;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password="
})
@EnabledIfEnvironmentVariable(named = "QIQI_LIVE_MODEL_CHART_TEST", matches = "true")
class QiqiA2aModelChartLiveTest {
    @Autowired DataAgentFactory factory;
    @Autowired IdentityService identities;
    @Autowired ChartArtifactStore charts;
    @Autowired AgentEventMapper mapper;

    @Test void rankingIncludesARealChartAfterPlanApprovalAndProjectsToMarkdown() throws Exception {
        assertThat(factory.modelConfigured()).isTrue();
        var identity = identities.findActiveByUsername("admin").orElseThrow();
        String session = "model-chart-" + UUID.randomUUID();
        var context = RuntimeContext.builder().userId(Long.toString(identity.id())).sessionId(session)
                .put(AnalysisMode.class, AnalysisMode.AUTO).build();
        var agent = factory.create(identity, false, AnalysisMode.AUTO);
        var paused = agent.streamEvents(new UserMessage("各部门订单量排名"), context)
                .collectList().block(Duration.ofMinutes(3));
        var confirmation = paused.stream().filter(RequireUserConfirmEvent.class::isInstance)
                .map(RequireUserConfirmEvent.class::cast).findFirst().orElseThrow();
        assertThat(paused).noneMatch(e -> e instanceof ToolResultEndEvent end
                && List.of("execute_sql", "generate_chart").contains(end.getToolCallName()));
        assertThat(confirmation.getToolCalls()).allSatisfy(call ->
                assertThat(call.getName()).isEqualTo("submit_analysis_plan"));
        // Approval is restricted to this synthetic test's analysis plan, never a live user session.
        var resume = UserMessage.builder().textContent("确认执行")
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, confirmation.getToolCalls().stream()
                        .map(call -> new ConfirmResult(true, call)).toList())).build();
        var continued = agent.streamEvents(resume, context).collectList().block(Duration.ofMinutes(3));
        assertThat(continued).noneMatch(e -> e instanceof RequireUserConfirmEvent || e instanceof ExceedMaxItersEvent);
        assertThat(continued).anyMatch(e -> e instanceof ToolResultEndEvent end
                && "generate_chart".equals(end.getToolCallName()) && end.getState() == ToolResultState.SUCCESS
                && end.getMetadata().containsKey("chart"));
        var trace = new RunTraceStore().start(identity.id(), session, false);
        var projection = new QiqiA2aEventProjection(charts, Long.toString(identity.id()));
        var projected = new ArrayList<AgentEvent>();
        for (var event : continued) {
            trace.accept(mapper.map(event));
            projected.addAll(projection.events(event, trace));
        }
        String report = projected.stream().filter(AgentResultEvent.class::isInstance).map(AgentResultEvent.class::cast)
                .findFirst().orElseThrow().getResult().getTextContent();
        assertThat(report).contains("```mermaid", "queryId").doesNotContain("图表暂无法展示", "### 执行记录");
        Path output = Path.of("target/model-chart-integration");
        Files.createDirectories(output);
        Files.writeString(output.resolve("report.md"), report);
    }
}
