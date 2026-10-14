package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.agent.*;
import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.network.*;
import dev.qiqi.dataagent.observability.*;
import dev.qiqi.dataagent.plan.*;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import dev.qiqi.dataagent.web.AgentEventMapper;
import dev.qiqi.dataagent.web.StreamEvent;
import io.agentscope.core.a2a.server.auth.*;
import io.agentscope.core.a2a.server.executor.runner.*;
import io.agentscope.core.a2a.server.hitl.HitlDurabilityCapability;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentStateStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/** The protocol adapter uses the same tools, identity scopes, plan gate and run journal as the UI. */
final class QiqiA2aRunner implements AgentRunner {
    private final DataAgentFactory factory;
    private final IdentityService identities;
    private final AnalysisPlanGate plans;
    private final RunCoordinator coordinator;
    private final RunTraceStore traces;
    private final AgentEventMapper mapper;
    private final CreativeFeature creative;
    private final WebSearchProperties webSearch;
    private final LocalWorkspace workspace;
    private final Duration timeout;
    private final QiqiA2aAttachments attachments;
    private final Map<String, RunCoordinator.Handle> running = new ConcurrentHashMap<>();

    QiqiA2aRunner(DataAgentFactory factory, IdentityService identities, AnalysisPlanGate plans,
                  RunCoordinator coordinator, RunTraceStore traces, AgentEventMapper mapper,
                  CreativeFeature creative, WebSearchProperties webSearch, LocalWorkspace workspace, Duration timeout,
                  dev.qiqi.dataagent.files.CsvFiles files) {
        this.factory = factory; this.identities = identities; this.plans = plans;
        this.coordinator = coordinator; this.traces = traces; this.mapper = mapper;
        this.creative = creative; this.webSearch = webSearch; this.workspace = workspace; this.timeout = timeout;
        this.attachments = new QiqiA2aAttachments(files);
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(30)) > 0)
            throw new IllegalArgumentException("run-timeout must be positive and at most 30 minutes");
    }
    @Override public String getAgentName() { return "qiqi-data-agent"; }
    @Override public String getAgentDescription() { return "按用户数据权限执行分析、计划确认、图表和证据报告"; }
    @Override public HitlDurabilityCapability hitlDurabilityCapability() { return HitlDurabilityCapability.LOCAL; }
    @Override public Optional<AgentStateStore> actualAgentStateStore() { return Optional.of(factory.stateStore()); }

    @Override public Flux<AgentEvent> streamEvents(List<Msg> messages, AgentRequestOptions options) {
        return Flux.defer(() -> {
            var auth = options.getA2aIdentity();
            if (auth == null || !auth.principal().isAuthenticated() || !auth.delegated()
                    || !Objects.equals(auth.userId(), options.getUserId()))
                return Flux.error(new A2aAuthException(401, "TRUSTED_IDENTITY_REQUIRED"));
            var identity = identities.findActiveById(auth.userId())
                    .orElseThrow(() -> new A2aAuthException(403, "USER_NOT_PROVISIONED"));
            if (messages == null || messages.isEmpty()) throw new IllegalArgumentException("Message is required");
            if (options.getSessionId() == null || options.getSessionId().isBlank()
                    || options.getTaskId() == null || options.getTaskId().isBlank())
                throw new IllegalArgumentException("A2A task and context are required");
            // Different calling agents cannot collide with each other or with native UI session ids.
            String conversation = "a2a-" + LocalWorkspace.key(auth.principal().getUsername()) + "-" + options.getSessionId();
            String session = LocalWorkspace.key(conversation);
            String user = Long.toString(identity.id());
            // Presentation state belongs to this subscription, never to the shared runner.
            var projection = new QiqiA2aEventProjection(new dev.qiqi.dataagent.chart.ChartArtifactStore(workspace), user);
            boolean resume = messages.stream().anyMatch(m -> m.getMetadata() != null
                    && m.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS));
            TurnSettings settings = resume
                    ? workspace.read(user, "protocol-options", options.getTaskId(), TurnSettings.class)
                        .orElseThrow(() -> new IllegalArgumentException("Pending task settings are missing"))
                    : settings(messages, options);
            if (settings.online() && !webSearch.configured()) throw new IllegalArgumentException("联网搜索尚未配置");
            if (settings.creative() && !creative.enabled()) throw new IllegalArgumentException("HyperFrames 尚未启用");
            if (!resume && plans.pending(user, session) != null)
                throw new IllegalArgumentException("请先确认或拒绝当前分析计划");
            var trace = traces.start(identity.id(), conversation, settings.online());
            RunCoordinator.Handle handle;
            try { handle = coordinator.start(trace); }
            catch (RuntimeException error) { trace.fail("SESSION_BUSY"); traces.persist(trace); throw error; }
            if (running.putIfAbsent(options.getTaskId(), handle) != null) {
                coordinator.release(handle); trace.fail("TASK_BUSY"); traces.persist(trace);
                throw new IllegalStateException("Task is already running");
            }
            return Flux.defer(() -> {
                if (resume) plans.clearPending(user, session); else plans.clearRound(user, session);
                workspace.write(user, "protocol-options", options.getTaskId(), settings);
                var agent = factory.create(identity, settings.online(), settings.mode(), settings.creative());
                String runtimeSession = session + (settings.creative() ? "-hyperframes" : "");
                var prepared = resume ? messages : attachments.prepare(QiqiA2aFileBridge.restore(messages, options), user, runtimeSession);
                var context = RuntimeContext.builder().userId(user)
                        .sessionId(runtimeSession)
                        .put(A2aPrincipal.class, auth.principal()).put(A2aIdentity.class, auth)
                        .put(NetworkAccess.class, new NetworkAccess(settings.online()))
                        .put(AnalysisMode.class, settings.mode()).put(RunCancellation.class, handle.cancellation()).build();
                handle.cancellation().onCancel(() -> agent.interrupt(context));
                long deadline = System.nanoTime() + timeout.toNanos();
                var cancellationReported = new java.util.concurrent.atomic.AtomicBoolean();
                return agent.streamEvents(prepared, context)
                        .doOnNext(event -> { if (event instanceof RequestStopEvent) cancellationReported.set(true); })
                        .takeUntilOther(handle.cancellation().signal())
                        // SDK requires an explicit terminal event; bare completion after cancel
                        // is otherwise classified as missing-result failure.
                        .concatWith(Flux.defer(() -> handle.cancellation().cancelled() && !cancellationReported.get()
                                ? Flux.just(new RequestStopEvent("USER_CANCELLED")) : Flux.empty()))
                        .timeout(Mono.delay(timeout), ignored -> Mono.delay(Duration.ofNanos(Math.max(0, deadline - System.nanoTime()))))
                        .timeout(Duration.ofMinutes(2))
                        .concatMap(raw -> {
                            // Validate public confirmation details BEFORE persisting a pending plan.
                            // Otherwise an unpublishable plan leaves a gate the user cannot answer.
                            AgentEvent publicEvent = projection.prepare(raw);
                            record(publicEvent, trace, user, session);
                            return Flux.fromIterable(projection.events(publicEvent, trace));
                        });
            }).doOnComplete(trace::complete)
              .doOnError(error -> { trace.fail("A2A_RUN_FAILED"); handle.cancellation().cancel(); })
              .doFinally(signal -> {
                  if (signal == SignalType.CANCEL) { trace.cancel(); handle.cancellation().cancel(); }
                  try { traces.persist(trace); }
                  finally { running.remove(options.getTaskId(), handle); coordinator.release(handle); }
              });
        });
    }

    private TurnSettings settings(List<Msg> messages, AgentRequestOptions options) {
        Object raw = options.getMetadata() == null ? null : options.getMetadata().get("qiqi");
        Map<?, ?> metadata = raw instanceof Map<?, ?> values ? values : Map.of();
        Object mode = metadata.get("analysisMode");
        return new TurnSettings(Boolean.TRUE.equals(metadata.get("online")),
                mode == null ? AnalysisMode.AUTO : AnalysisMode.valueOf(String.valueOf(mode)),
                creative.invoked(messages.stream().map(Msg::getTextContent).filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.joining("\n"))));
    }

    private void record(AgentEvent raw, RunTrace trace, String user, String session) {
        trace.accept(mapper.map(raw));
        if (raw instanceof RequireUserConfirmEvent confirm) {
            confirm.getToolCalls().stream().filter(call -> SubmitAnalysisPlanTool.NAME.equals(call.getName()))
                    .findFirst().ifPresent(call -> {
                        plans.savePending(user, session, new AnalysisPlanGate.PendingCall(call.getId(), call.getName(), call.getInput()));
                        var plan = AnalysisPlan.fromInput(call.getInput());
                        trace.accept(new StreamEvent("PLAN_CARD", Map.of("toolCallId", call.getId(), "title", plan.title(),
                                "sections", plan.sections(), "deliverables", plan.deliverables())));
                    });
            trace.awaitConfirmation();
        }
    }
    @Override public void stop(String taskId) {
        var handle = running.get(taskId);
        if (handle != null) coordinator.cancel(handle.trace().id(), handle.trace().owner());
    }
    record TurnSettings(boolean online, AnalysisMode mode, boolean creative) {}
}
