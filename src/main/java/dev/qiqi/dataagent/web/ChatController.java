package dev.qiqi.dataagent.web;

import dev.qiqi.dataagent.agent.DataAgentService;
import dev.qiqi.dataagent.agent.CreativeFeature;
import dev.qiqi.dataagent.plan.AnalysisPlan;
import dev.qiqi.dataagent.plan.AnalysisPlanGate;
import dev.qiqi.dataagent.plan.SubmitAnalysisPlanTool;
import dev.qiqi.dataagent.plan.ToolArgumentContent;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import dev.qiqi.dataagent.chart.ChartProperties;
import jakarta.validation.Valid;
import dev.qiqi.dataagent.network.WebSearchProperties;
import dev.qiqi.dataagent.observability.RunTrace;
import dev.qiqi.dataagent.observability.RunTraceStore;
import org.springframework.web.bind.annotation.PathVariable;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.SignalType;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class ChatController {
    private final DataAgentService agent;
    private final CreativeFeature creative;
    private final IdentityService identities;
    private final AgentEventMapper eventMapper;
    private final ChartProperties charts;
    private final WebSearchProperties webSearch;
    private final RunTraceStore traces;
    private final dev.qiqi.dataagent.agent.RunCoordinator coordinator;
    private final AnalysisPlanGate plans;
    private final Duration runTimeout;
    private final boolean a2aEnabled;

    public ChatController(DataAgentService agent, CreativeFeature creative, IdentityService identities, AgentEventMapper eventMapper, ChartProperties charts, WebSearchProperties webSearch, RunTraceStore traces, dev.qiqi.dataagent.agent.RunCoordinator coordinator, AnalysisPlanGate plans,
                          Duration runTimeout) {
        this(agent, creative, identities, eventMapper, charts, webSearch, traces, coordinator, plans, runTimeout, false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ChatController(DataAgentService agent, CreativeFeature creative, IdentityService identities, AgentEventMapper eventMapper, ChartProperties charts, WebSearchProperties webSearch, RunTraceStore traces, dev.qiqi.dataagent.agent.RunCoordinator coordinator, AnalysisPlanGate plans,
                          @org.springframework.beans.factory.annotation.Value("${qiqi.model.run-timeout:10m}") Duration runTimeout,
                          @org.springframework.beans.factory.annotation.Value("${qiqi.a2a.enabled:false}") boolean a2aEnabled) {
        this.agent = agent;
        this.creative = creative;
        this.identities = identities;
        this.eventMapper = eventMapper;
        this.charts = charts;
        this.webSearch = webSearch;
        this.traces = traces;
        this.coordinator = coordinator;
        this.plans = plans;
        if (runTimeout.isNegative() || runTimeout.isZero() || runTimeout.compareTo(Duration.ofMinutes(30)) > 0)
            throw new IllegalArgumentException("run-timeout must be positive and at most 30 minutes");
        this.runTimeout = runTimeout;
        this.a2aEnabled = a2aEnabled;
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<StreamEvent>> stream(
            @RequestHeader("X-Qiqi-User") String username,
            @Valid @RequestBody ChatRequest request) {
        // 先在服务端确认身份，再进入 Agent。当前请求头只是演示入口，生产环境应替换成 SSO/JWT。
        UserIdentity identity = identities.findActiveByUsername(username)
                .orElseThrow(() -> new SecurityException("Unknown or inactive demo user"));

        // conversationId 对应 AgentScope 的 sessionId；未提供时创建新会话，提供时继续旧会话。
        String conversationId = request.conversationId() == null || request.conversationId().isBlank()
                ? "qiqi-" + UUID.randomUUID() : request.conversationId().trim();

        if (request.online() && !webSearch.configured())
            throw new IllegalArgumentException("联网搜索尚未配置，请关闭联网开关或配置服务端 Tavily Key。");
        boolean useCreative = creative.invoked(request.query());
        if (useCreative && !creative.enabled())
            throw new IllegalArgumentException("请先在设置 → 创意功能中开启 HyperFrames skill。");
        if (useCreative && request.plan() != null)
            throw new IllegalArgumentException("请先完成当前分析计划，再单独发起 /hyperframes 消息。");

        return Flux.defer(() -> {
            RunTrace trace = traces.start(identity.id(), conversationId, request.online());
            dev.qiqi.dataagent.agent.RunCoordinator.Handle handle;
            try { handle = coordinator.start(trace); }
            catch (RuntimeException error) { trace.fail("SESSION_BUSY"); traces.persist(trace); throw error; }
            long[] lastSaved = {0}, lastPublished = {0};
            // A total deadline applies even when tools keep producing events.
            long deadlineNanos = System.nanoTime() + runTimeout.toNanos();
            String userId = Long.toString(identity.id());
            String sessionId = LocalWorkspace.key(conversationId);
            var pending = plans.pending(userId, sessionId);
            if (useCreative && pending != null)
                throw new IllegalArgumentException("当前会话有待确认的分析计划，请先完成后再使用 /hyperframes。");
            boolean resumePlan = pending != null || request.plan() != null;
            if (!resumePlan) plans.clearRound(userId, sessionId);
            Flux<StreamEvent> events = Flux.defer(() -> (resumePlan
                    ? agent.stream(resumeMessage(request, userId, sessionId, pending), conversationId, identity, request.online(), request.analysisMode(), handle.cancellation())
                    : useCreative
                    ? agent.stream(new UserMessage(request.query().trim()), conversationId, identity, request.online(), request.analysisMode(), true, handle.cancellation())
                    : agent.stream(new UserMessage(request.query().trim()), conversationId, identity, request.online(), request.analysisMode(), handle.cancellation())))
                    .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                    .concatMap(raw -> {
                        if (raw instanceof RequireUserConfirmEvent confirm) {
                            StreamEvent card = planCard(confirm, userId, sessionId);
                            if (card != null) {
                                trace.accept(card);
                                trace.awaitConfirmation();
                                traces.persist(trace);
                                return Flux.just(card, executionEvent(trace));
                            }
                        }
                        StreamEvent event = eventMapper.map(raw);
                        trace.accept(event);
                        long now = System.nanoTime();
                        boolean boundary = event.type().endsWith("_END") || event.type().equals("TOOL_RESULT_START")
                                || event.type().equals("TOOL_CALL_START") || event.type().equals("EXCEED_MAX_ITERS");
                        if (boundary || now - lastSaved[0] > 1_000_000_000L) { traces.persist(trace); lastSaved[0] = now; }
                        boolean publish = boundary || now - lastPublished[0] > 250_000_000L;
                        if (publish) lastPublished[0] = now;
                        // Tool/thinking/provider payloads stay behind the normalized, sanitized projection.
                        boolean forward = java.util.Set.of("TEXT_BLOCK_DELTA", "AGENT_END", "EXCEED_MAX_ITERS").contains(event.type());
                        if (forward && publish) return Flux.just(event, executionEvent(trace));
                        if (forward) return Flux.just(event);
                        return publish ? Flux.just(executionEvent(trace)) : Flux.empty();
                    })
                    .timeout(reactor.core.publisher.Mono.delay(runTimeout), ignored ->
                            reactor.core.publisher.Mono.delay(Duration.ofNanos(Math.max(0, deadlineNanos - System.nanoTime()))))
                    .timeout(Duration.ofMinutes(2))
                    .onErrorResume(error -> {
                        String code = !agent.modelConfigured() ? "MODEL_NOT_CONFIGURED"
                                : error instanceof TimeoutException ? "RUN_TIMEOUT" : "AGENT_FAILED";
                        trace.fail(code);
                        handle.cancellation().cancel();
                        String message = code.equals("MODEL_NOT_CONFIGURED") ? "模型尚未配置，请先配置模型 Key。"
                                : code.equals("RUN_TIMEOUT") ? "分析达到时间限制，已保留进度与证据，可继续剩余任务。" : "分析执行失败，请凭运行编号检查服务端配置与服务状态。";
                        return Flux.just(new StreamEvent("ERROR", Map.of("message", message, "code", code, "runId", trace.id())));
                    });
            return Flux.concat(Flux.just(new StreamEvent("RUN_START", Map.of("run", trace.snapshot()))), events,
                            Flux.defer(() -> { trace.complete(); traces.persist(trace); return Flux.just(executionEvent(trace), new StreamEvent("RUN_END", Map.of("run", trace.snapshot()))); }))
                    .doFinally(signal -> {
                        if (signal == SignalType.CANCEL) { trace.cancel(); handle.cancellation().cancel(); }
                        try { traces.persist(trace); } finally { coordinator.release(handle); }
                    });
        }).map(event -> ServerSentEvent.<StreamEvent>builder(event).event(event.type()).build());
    }

    private Msg resumeMessage(ChatRequest request, String userId, String sessionId, AnalysisPlanGate.PendingCall pending) {
        if (pending == null) throw new IllegalArgumentException("当前没有待确认的分析计划。");
        if (request.plan() != null && request.plan().toolCallId() != null
                && !request.plan().toolCallId().isBlank() && !request.plan().toolCallId().equals(pending.id()))
            throw new IllegalArgumentException("待确认的计划已变化，请刷新后再操作。");
        boolean confirmed = request.plan() != null && request.plan().confirmed();
        String feedback = request.plan() != null && request.plan().feedback() != null && !request.plan().feedback().isBlank()
                ? request.plan().feedback().trim() : request.query().trim();
        if (!confirmed && feedback.isBlank()) throw new IllegalArgumentException("请写下修改意见。");
        Map<String, Object> input = new HashMap<>(pending.input() == null ? Map.of() : pending.input());
        if (!confirmed) input.put("userFeedback", feedback);
        plans.clearPending(userId, sessionId);
        var call = ToolUseBlock.builder().id(pending.id()).name(pending.name()).input(input)
                .content(ToolArgumentContent.json(input)).build();
        return UserMessage.builder().textContent(confirmed ? "开始任务" : feedback)
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(new ConfirmResult(true, call))))
                .build();
    }

    private StreamEvent planCard(RequireUserConfirmEvent confirm, String userId, String sessionId) {
        var call = confirm.getToolCalls().stream()
                .filter(tool -> SubmitAnalysisPlanTool.NAME.equals(tool.getName())).findFirst().orElse(null);
        if (call == null) return null;
        plans.savePending(userId, sessionId, new AnalysisPlanGate.PendingCall(call.getId(), call.getName(), call.getInput()));
        AnalysisPlan plan = AnalysisPlan.fromInput(call.getInput());
        return new StreamEvent("PLAN_CARD", Map.of(
                "toolCallId", call.getId(),
                "title", plan.title(),
                "sections", plan.sections(),
                "deliverables", plan.deliverables()));
    }

    private StreamEvent executionEvent(RunTrace trace) {
        return new StreamEvent("EXECUTION_UPDATE", Map.of("execution", trace.execution().snapshot()));
    }

    @GetMapping("/runs/{runId}/execution")
    public dev.qiqi.dataagent.observability.ExecutionJournal.Snapshot execution(
            @RequestHeader("X-Qiqi-User") String username, @PathVariable String runId) {
        UserIdentity identity = identities.findActiveByUsername(username)
                .orElseThrow(() -> new SecurityException("Unknown or inactive demo user"));
        return traces.execution(runId, identity.id());
    }

    @GetMapping("/runs/{runId}")
    public RunTrace.Snapshot run(@RequestHeader("X-Qiqi-User") String username, @PathVariable String runId) {
        UserIdentity identity = identities.findActiveByUsername(username)
                .orElseThrow(() -> new SecurityException("Unknown or inactive demo user"));
        return traces.require(runId, identity.id());
    }

    @PostMapping("/runs/{runId}/cancel")
    public RunTrace.Snapshot cancel(@RequestHeader("X-Qiqi-User") String username, @PathVariable String runId) {
        UserIdentity identity = identities.findActiveByUsername(username)
                .orElseThrow(() -> new SecurityException("Unknown or inactive demo user"));
        traces.require(runId, identity.id());
        coordinator.cancel(runId, identity.id());
        return traces.require(runId, identity.id());
    }

    @GetMapping("/meta")
    public Map<String, Object> meta(@RequestHeader(value = "X-Qiqi-User", required = false) String username) {
        Map<String, Object> metadata = new HashMap<>(Map.of("name", "Qiqi DataAgent", "modelConfigured", agent.modelConfigured(),
                "chartEnabled", charts.enabled(), "webSearchEnabled", webSearch.configured(), "toolDiscoveryEnabled", true, "workspaceEnabled", true, "executionEnabled", true));
        metadata.put("demoUserSelectionEnabled", !a2aEnabled);
        if (a2aEnabled) {
            // The A2A API filter verifies WAT and replaces this header before routing to this controller.
            UserIdentity user = identities.findActiveByUsername(username)
                    .orElseThrow(() -> new SecurityException("Unknown or inactive authenticated user"));
            metadata.put("currentUser", publicIdentity(user));
            metadata.put("demoUsers", List.of(publicIdentity(user)));
        } else {
            metadata.put("demoUsers", identities.listDemoUsers().stream().map(ChatController::publicIdentity).toList());
        }
        return metadata;
    }

    private static Map<String, Object> publicIdentity(UserIdentity user) {
        return Map.of("username", user.username(), "displayName", user.displayName(),
                "dataScope", user.dataScope(), "departmentId", user.departmentId() == null ? "" : user.departmentId());
    }

}
