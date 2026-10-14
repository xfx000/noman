package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.agent.*;
import dev.qiqi.dataagent.identity.*;
import dev.qiqi.dataagent.network.WebSearchProperties;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.plan.*;
import dev.qiqi.dataagent.storage.*;
import dev.qiqi.dataagent.web.AgentEventMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.a2a.server.auth.*;
import io.agentscope.core.a2a.server.executor.runner.AgentRequestOptions;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QiqiA2aRunnerTest {
    @TempDir Path directory;
    private final DataAgentFactory factory = mock(DataAgentFactory.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final ReActAgent agent = mock(ReActAgent.class);
    private final UserIdentity alice = new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L);
    private QiqiA2aRunner runner() {
        var json = new ObjectMapper();
        var workspace = new LocalWorkspace(new StorageProperties(directory), json);
        when(identities.findActiveById("2")).thenReturn(Optional.of(alice));
        when(factory.create(eq(alice), eq(false), any(), eq(false))).thenReturn(agent);
        return new QiqiA2aRunner(factory, identities, new AnalysisPlanGate(workspace, json), new RunCoordinator(),
                new RunTraceStore(workspace), new AgentEventMapper(json), mock(CreativeFeature.class),
                new WebSearchProperties(false, "", Duration.ofSeconds(5)), workspace, Duration.ofSeconds(5),
                new dev.qiqi.dataagent.files.CsvFiles(workspace));
    }
    private AgentRequestOptions options(String task, String caller) {
        var result = new AgentRequestOptions();
        result.setTaskId(task); result.setSessionId("session"); result.setUserId("2");
        var auth = A2aAuthentication.delegated(A2aPrincipal.authenticated(caller, Map.of()), "2");
        result.setA2aIdentity(auth.toIdentity()); result.setA2aPrincipal(auth.getPrincipal());
        result.setMetadata(Map.of("qiqi", Map.of("analysisMode", "REVIEW")));
        return result;
    }
    @Test void trustedIdentityAndModeReachRuntimeButPrivateEventsDoNotLeave() throws Exception {
        var runner = runner();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.just(
                new ThinkingBlockDeltaEvent("r", "secret", "private reasoning"),
                new ToolCallStartEvent("r", "call", "lookup"),
                new ToolCallDeltaEvent("r", "call", "lookup", "{\"token\":\"private-key\"}"),
                new ToolCallEndEvent("r", "call", "lookup"),
                new ToolResultTextDeltaEvent("r", "call", "lookup", "private-tool-body-42"),
                new ToolResultEndEvent("r", "call", "lookup", ToolResultState.SUCCESS),
                new TextBlockDeltaEvent("r", "answer", "公开结论"),
                new AgentResultEvent(new AssistantMessage("公开结论")), new AgentEndEvent("r")));
        var output = runner.streamEvents(List.of(new UserMessage("query")), options("t1", "fsb")).collectList().block();
        String wire = new ObjectMapper().writeValueAsString(output);
        assertThat(wire).contains("公开结论", "tool_use", "tool_result", "_agentscope_tool_result_state", "success")
                .doesNotContain("private reasoning", "private-key", "private-tool-body-42", "qiqi.execution.v1", "qiqi-progress");
        var context = ArgumentCaptor.forClass(RuntimeContext.class);
        verify(agent).streamEvents(anyList(), context.capture());
        assertThat(context.getValue().getUserId()).isEqualTo("2");
        assertThat(context.getValue().getSessionId()).isEqualTo(LocalWorkspace.key("a2a-" + LocalWorkspace.key("fsb") + "-session"));
        verify(factory).create(alice, false, AnalysisMode.REVIEW, false);
    }
    @Test void inlineFilesReachNativeStoreInTheExactAgentRuntimeScope() {
        var runner = runner();
        var options = options("t-file", "fsb");
        options.setMetadata(Map.of("_qiqi_inline_files", List.of(Map.of(
                "filename", "data.csv", "mediaType", "text/csv", "raw", "eAoxCg=="))));
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenAnswer(invocation -> {
            List<Msg> messages = invocation.getArgument(0);
            RuntimeContext context = invocation.getArgument(1);
            var files = new dev.qiqi.dataagent.files.CsvFiles(new LocalWorkspace(new StorageProperties(directory), new ObjectMapper()));
            var uploaded = files.list(context.getUserId(), context.getSessionId()).getFirst();
            assertThat(uploaded.name()).isEqualTo("data.csv");
            assertThat(messages.stream().map(Msg::getTextContent).toList()).anyMatch(text -> text.contains(uploaded.fileId()));
            assertThat(messages.stream().flatMap(message -> message.getContent().stream())).allMatch(block -> block instanceof TextBlock);
            assertThat(files.require(context.getUserId(), context.getSessionId(), uploaded.fileId()).rows()).containsExactly(List.of("1"));
            return Flux.just(new AgentResultEvent(new AssistantMessage("done")));
        });
        assertThat(runner.streamEvents(List.of(new UserMessage("analyze")), options).collectList().block()).isNotEmpty();
        verify(agent).streamEvents(anyList(), any(RuntimeContext.class));
    }
    @Test void missingTrustedIdentityNeverStartsAnAgent() {
        var runner = runner();
        var options = options("t1", "fsb"); options.setA2aIdentity(null);
        assertThatThrownBy(() -> runner.streamEvents(List.of(new UserMessage("query")), options).collectList().block())
                .isInstanceOf(A2aAuthException.class);
        verifyNoInteractions(agent);
    }
    @Test void planConfirmationContainsPublicDetailsWithoutChangingExecutionArguments() {
        var runner = runner();
        Map<String, Object> plan = Map.of("title", "销售分析", "metrics", List.of("收入"), "tables", List.of("sales"),
                "sections", List.of(Map.of("title", "销售趋势", "items", List.of("月度收入变化"))),
                "deliverables", List.of(Map.of("title", "趋势图", "detail", "折线图")), "privateToken", "do-not-display");
        ToolUseBlock call = ToolUseBlock.builder().id("plan-1").name("submit_analysis_plan").input(plan).build();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class)))
                .thenReturn(Flux.just(new RequireUserConfirmEvent("reply", List.of(call))));
        var output = runner.streamEvents(List.of(new UserMessage("query")), options("plan-task", "fsb")).collectList().block();
        var prompt = output.stream().filter(RequireUserConfirmEvent.class::isInstance)
                .map(RequireUserConfirmEvent.class::cast).findFirst().orElseThrow().getToolCalls().getFirst();
        assertThat(prompt.getContent()).contains("销售分析", "收入", "sales", "销售趋势", "月度收入变化", "趋势图", "折线图")
                .doesNotContain("do-not-display", "privateToken");
        assertThat(prompt.getId()).isEqualTo(call.getId());
        assertThat(prompt.getInput()).isEqualTo(plan);
        assertThat(call.getContent()).isNull();
    }
    @Test void cancellationInterruptsTheAgentAndReleasesTheSession() {
        var runner = runner();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.never());
        var emitted = new java.util.concurrent.CopyOnWriteArrayList<AgentEvent>();
        var subscription = runner.streamEvents(List.of(new UserMessage("query")), options("t1", "fsb")).subscribe(emitted::add);
        runner.stop("t1");
        verify(agent).interrupt(any(RuntimeContext.class));
        assertThat(emitted).anyMatch(event -> event instanceof RequestStopEvent);
        subscription.dispose();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.just(new AgentResultEvent(new AssistantMessage("done"))));
        assertThat(runner.streamEvents(List.of(new UserMessage("next")), options("t2", "fsb")).collectList().block()).isNotEmpty();
    }
    @Test void unpublishablePlanDoesNotLeaveAnUnanswerablePendingConfirmation() {
        var runner = runner();
        var oversized = ToolUseBlock.builder().id("oversized").name("submit_analysis_plan")
                .input(Map.of("title", "x".repeat(QiqiA2aPlanPrompt.MAX_PROMPT_CHARS + 1))).build();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class)))
                .thenReturn(Flux.just(new RequireUserConfirmEvent("reply", List.of(oversized))));
        assertThatThrownBy(() -> runner.streamEvents(List.of(new UserMessage("query")), options("oversized-task", "fsb"))
                .collectList().block()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("计划过长");
        when(agent.streamEvents(anyList(), any(RuntimeContext.class)))
                .thenReturn(Flux.just(new AgentResultEvent(new AssistantMessage("retry succeeded"))));
        var next = runner.streamEvents(List.of(new UserMessage("retry")), options("retry-task", "fsb")).collectList().block();
        assertThat(next).anyMatch(event -> event instanceof AgentResultEvent);
    }
}
