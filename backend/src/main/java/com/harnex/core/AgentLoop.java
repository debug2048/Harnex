package com.harnex.core;
import com.harnex.snapshot.SnapshotCaptureContext;
import com.harnex.snapshot.SnapshotModels;

import com.harnex.todo.TodoStore;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harnex.audit.LlmAuditLog;
import com.harnex.config.AgentConfig;
import com.harnex.config.ProjectRuntime;
import com.harnex.conversation.AgentExecutionSearch;
import com.harnex.image.AgentImageService;
import com.harnex.memory.CoreMemory;
import com.harnex.middleware.SensitiveDataMiddleware;
import com.harnex.provider.ProviderCallScope;
import com.harnex.provider.ProviderException;
import com.harnex.middleware.MiddlewareChain;
import com.harnex.middleware.SummarizationMiddleware;
import com.harnex.model.ChatMessage;
import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.model.ToolCall;
import com.harnex.provider.ModelProvider;
import com.harnex.provider.NativeResponseReplay;
import com.harnex.provider.ProviderRouter;
import com.harnex.run.RunControlSignal;
import com.harnex.run.RunInputCheckpoint;
import com.harnex.session.SessionStore;
import com.harnex.snapshot.SnapshotService;
import com.harnex.tool.*;
import com.harnex.toolset.ToolsetRegistry;
import com.harnex.conversation.context.MessageBudget;

import lombok.extern.slf4j.Slf4j;

/**
 * Bounded step state machine. Context, model exchange, tool batches and final persistence have dedicated collaborators.
 */
@Slf4j
@Component
@ProjectRuntime
public class AgentLoop implements AgentExecutionPort {
    private final TodoStore todoStore;

    private final AgentContextAssembler contextAssembler;
    private final AgentModelTurn modelTurns;
    private final AgentToolBatch toolBatches;
    private final AgentStepLifecycle lifecycle;
    private final ObjectMapper M = new ObjectMapper();
    private final AgentConfig cfg;
    private final ProviderRouter router;
    private final ToolRegistry toolRegistry;
    private final MiddlewareChain chain;
    private final SummarizationMiddleware summariser;
    private final LlmAuditLog auditLog;
    /**
     * Optional — only present in the Spring runtime. Lets the final {@code sessions.save} defer to a tombstone marker
     * set by {@link com.harnex.web.api.conversation.ConversationsController} when the user deletes a thread mid-run, so we don't
     * resurrect the JSON we just wiped.
     */
    private final RunInputCheckpoint runInputs;
    @Autowired(required = false)
    private AgentImageService agentImages;
    @Autowired(required = false)
    private AgentExecutionSearch executionSearch;
    @Autowired(required = false)
    private AgentContextAdapter contextAdapter;
    @Autowired(required = false)
    private AgentHistoryContext historyContext;

    public AgentLoop(AgentConfig cfg, ProviderRouter router, ToolRegistry toolRegistry, ToolsetRegistry toolsets,
        ParallelToolExecutor toolExecutor, MiddlewareChain chain, PromptBuilder promptBuilder, SessionStore sessions,
        SummarizationMiddleware summariser, SnapshotService snapshots, CoreMemory coreMemory,
        LlmAuditLog auditLog, ThreadExecutionGuard executionGuard,
        SensitiveDataMiddleware sensitiveData, RunInputCheckpoint runInputs, TodoStore todoStore) {
        this.todoStore = todoStore;
        this.cfg = cfg;
        this.router = router;
        this.toolRegistry = toolRegistry;
        this.chain = chain;
        this.summariser = summariser;
        this.auditLog = auditLog;
        this.runInputs = runInputs == null ? RunInputCheckpoint.noop() : runInputs;
        this.contextAssembler = new AgentContextAssembler(promptBuilder, chain, sessions, toolsets, router);
        this.modelTurns = new AgentModelTurn(cfg, router, summariser);
        this.toolBatches = new AgentToolBatch(toolRegistry, toolExecutor, snapshots, sensitiveData, chain);
        this.lifecycle = new AgentStepLifecycle(chain, sessions, coreMemory, executionGuard, sensitiveData);
    }

    public StepLimits defaultStepLimits(Integer requested) {
        return StepLimits.resolve(cfg, requested, cfg.getOrdinaryMaxIterations());
    }

    @Override
    public StepResult executeStep(StepRequest request, AgentExecutionContext execution) {
        ConversationThread thread = request.thread();
        AgentExecutionOptions options = request.options();
        Consumer<StreamEvent> emit = execution.events();
        AtomicReference<AgentCtx> ctxRef = execution.contextRef();
        Consumer<AgentCtx> onCtxReady = execution.onContextReady();
        SubAgentBudget parentBudget = execution.parentBudget();
        String inheritedRunId = execution.runId();
        SnapshotCaptureContext inheritedSnapshotContext = execution.snapshotContext();
        long tokensBefore = parentBudget == null ? 0L : parentBudget.getTokensUsed();
        AgentCtx ctx = new AgentCtx(thread, emit);
        ctx.setTodoStore(todoStore);
        ctx.setOptions(options);
        // Parent's tracker takes priority so token/cost + ask accounting is shared across the whole
        // family for one user turn; otherwise allocate a fresh root-scope budget. Iterations are NOT
        // tracked here as a gate — each agent bounds its own loop locally (see loopBound below).
        // The family-wide sub-agent run count is enforced by the same budget in SubAgentExecutor
        // via harnex.subagent.max-runs-per-turn; maxDepth / maxPerThread are additional recursion
        // and concurrency guards. The token cap stays at 0 (=unlimited) by default; cost-capped
        // deployments can surface a real limit via config.
        SubAgentBudget budget =
            parentBudget != null ? parentBudget : new SubAgentBudget(cfg.getSubagent().getMaxRunsPerTurn(), 0L);
        ctx.setBudget(budget);
        if (ctxRef != null) {
            ctxRef.set(ctx);
        }
        // Bind the executing thread so cancel() can interrupt an in-flight provider read instead
        // of waiting for the next iteration. The provider's BufferedReader.readLine throws
        // InterruptedIOException when the worker is interrupted, which is then mapped to a
        // ProviderException("network", ...) and \u2014 because emitted=true once any text/thinking
        // delta has gone out \u2014 propagates upward without spurious failover. Cleared in finally
        // to avoid a stale interrupt being observed by whoever runs next on this pool thread.
        final Thread worker = Thread.currentThread();
        ctx.onCancel(worker::interrupt);
        final String runId = inheritedRunId == null || inheritedRunId.isBlank()
            ? "run_" + UUID.randomUUID().toString().replace("-", "") : inheritedRunId;
        ctx.setPendingSteering(() -> runInputs.hasPendingSteering(runId));

        try (var configuration = router.openConfigurationScope();
            var callScope = ProviderCallScope.open(new ProviderCallScope.Context(
            runId, thread.getId(), execution.stepId(), "agent", ctx::isCancelled, ctx::registerCancellation, ctx::emit,true,
            contextAdapter == null ? null : (provider,model) -> contextAdapter.validate(runId,provider,model)))) {
            if (onCtxReady != null) onCtxReady.accept(ctx);
            var prepared = contextAssembler.prepare(ctx, options, execution, runId, historyContext, agentImages);
            Set<String> allowedTools = prepared.allowedTools();
            ToolContext toolCtx = prepared.toolContext();
            AgentStepState state = prepared.state();

            for (int iter = 0; iter < state.loopBound; iter++) {
                final boolean capFinalization = !state.unlimited && iter >= state.rawCap;
                RunControlSignal.Decision beforeModel = ctx.controlDecision();
                if (beforeModel == RunControlSignal.Decision.RUN_CANCEL) break;
                if (beforeModel == RunControlSignal.Decision.PAUSE
                    || beforeModel == RunControlSignal.Decision.STEP_CANCEL) {
                    AgentStepState.acknowledgeControlCheckpoint(ctx, beforeModel, "MODEL");
                    break;
                }
                if (ctx.isCancelled() || Thread.currentThread().isInterrupted()) {
                    // Honour both cooperative cancellation (ctx.cancel) and a hard interrupt of the
                    // worker thread (e.g. SubAgentExecutor timing out and cancelling the Future).
                    // Without the interrupt check, a sub-agent loop kept firing tool calls in the
                    // background after the parent had already returned with a timeout marker.
                    if (Thread.currentThread().isInterrupted() && !ctx.isCancelled()) {
                        ctx.cancel();
                    }
                    log.warn("Agent loop cancelled (cancelled={}, interrupted={}) at iteration {}", ctx.isCancelled(),
                        Thread.currentThread().isInterrupted(), iter);
                    break;
                }
                if (thread.getSubagentDepth() > 0 && runInputs.hasPendingSteering(runId)) {
                    ctx.setStopReason(StepResult.Reason.SUPERSEDED);
                    ctx.emit(StreamEvent.of("subagent_interrupted", Map.of("reason", "parent_steering",
                        "phase", "BEFORE_MODEL", "iteration", iter)));
                    break;
                }
                if (thread.getSubagentDepth() == 0) {
                    RunInputCheckpoint.ApplyResult steering = runInputs.applySteering(runId, thread,
                        "BEFORE_MODEL:" + iter, ctx::emit, () -> !ctx.isCancelled()
                            && ctx.controlDecision() != RunControlSignal.Decision.RUN_CANCEL);
                    if (steering.applied()) {
                        ctx.clearRequiredInput();
                        state.steeringApplied();
                    }
                }
                // The shared budget gates two family-wide resources: token/cost (checked here) and
                // the total number of sub-agent runs (checked in SubAgentExecutor at delegation
                // time, not here). A delegating root agent observes the cost of every descendant via
                // the shared budget, and a cost-capped deployment stops the whole family here.
                // Iterations are bounded per-agent by loopBound above, not family-wide. Record this
                // iteration for observability.
                if (!budget.checkLimits()) {
                    String reason =
                        budget.getExhaustionReason() == null ? "shared budget exhausted" : budget.getExhaustionReason();
                    log.warn("Shared sub-agent budget exhausted at iteration {} (depth={}): {}", iter,
                        thread.getSubagentDepth(), reason);
                    ctx.emit(StreamEvent.of("error", Map.of("reason", "budget_exhausted", "detail", reason,
                        "iterationsUsed", budget.getIterationsUsed(), "tokensUsed", budget.getTokensUsed())));
                    break;
                }
                budget.recordIteration();
                AgentRuntimeBudget runtime = ctx.getRuntimeBudget();
                final boolean runtimeFinalization = thread.getSubagentDepth() > 0
                    && runtime != null && runtime.shouldFinalize();
                if (!state.noProgressCheckpoint && runtime != null && runtime.checkpointDue()) {
                    state.noProgressCheckpoint = true;
                    state.runtimeCheckpoint = true;
                }
                boolean checkpointTurn = state.noProgressCheckpoint && !capFinalization && !state.noProgressFinalization
                    && !runtimeFinalization;
                boolean finalizationTurn = capFinalization || checkpointTurn || state.noProgressFinalization
                    || runtimeFinalization;
                ctx.setIteration(iter);

                // Approaching the work cap: inject a one-shot system_reminder so the model knows
                // it has only N tool-capable iterations left and should wrap up / delegate. Once
                // the work cap is reached we switch to a no-tool finalization grace instead of
                // cutting the run off immediately.
                if (!state.unlimited && !finalizationTurn) {
                    // Local per-agent remaining: this agent's own cap minus the iterations it has
                    // run. Sub-agents have their own independent cap, so this is purely local.
                    int remaining = state.rawCap - iter;
                    if ((remaining == 3 || remaining == 1) && state.firedIterationWarnings.add(remaining)) {
                        String action = remaining <= 1 ? " Please summarise progress and finalise your answer now."
                            : " Please summarise progress and finalise your answer, or delegate a well-scoped"
                                + " subtask only if enough iterations remain for it to inspect and return.";
                        String reminder = "[system_reminder] " + remaining + " iteration" + (remaining == 1 ? "" : "s")
                            + " remaining before max_iterations cap." + action;
                        ctx.queueRequestReminder("max-iterations-warning:" + remaining, reminder);
                        ctx.emit(
                            StreamEvent.of("notice", Map.of("kind", "max_iterations_warning", "remaining", remaining)));
                    }
                }
                if (checkpointTurn && state.firedFinalizationWarnings.add(iter)) {
                    String reminder = (state.runtimeCheckpoint
                        ? "[system_reminder] execution time checkpoint reached. Do not call tools in this turn. "
                        : "[system_reminder] recurring tool work detected. Do not call tools in this turn. ")
                        + "Write a concise progress checkpoint with: current objective, checked files, key findings, "
                        + "completed work and unresolved issues. "
                        + (state.runtimeCheckpoint
                            ? "If the completion criteria are satisfied, deliver the final result with "
                                + "SUBTASK_STATUS: COMPLETE. Otherwise record the next concrete action; tools resume "
                                + "after the checkpoint and productive work may continue within the hard limit."
                            : "Record one materially different next action. This is not the final answer; "
                                + "tool access resumes after the checkpoint.");
                    ctx.queueRequestReminder("no-progress-checkpoint:" + iter, reminder);
                    ctx.emit(StreamEvent.of("notice", Map.of("kind", state.runtimeCheckpoint
                        ? "runtime_checkpointing" : "no_progress_checkpointing",
                        "policy", "checkpoint_then_resume")));
                } else if (runtimeFinalization && state.firedFinalizationWarnings.add(iter)) {
                    ctx.queueRequestReminder("runtime-finalization:" + iter,
                        "Execution time is nearly exhausted. Do not call tools. Return a concise handoff with "
                            + "completed work, evidence, remaining work and the next action. If the completion "
                            + "criteria are satisfied, report COMPLETE; otherwise a sub-agent must end with "
                            + "SUBTASK_STATUS: BUDGET_EXHAUSTED. Time exhaustion is not an external blocker.");
                    ctx.emit(StreamEvent.of("notice", Map.of("kind", "runtime_finalizing",
                        "remainingMs", runtime.remainingMs())));
                } else if (state.noProgressFinalization && state.firedFinalizationWarnings.add(iter)) {
                    String reason = "similar tool work recurred after a progress checkpoint";
                    String reminder = "[system_reminder] no-progress protection activated: " + reason + ". "
                        + "Do not call tools. Produce the best continuation summary now, preserving: current objective, "
                        + "checked files, key findings and decisions, completed work, unresolved issues, and concrete "
                        + "next steps. Clearly mark anything not verified or incomplete.";
                    ctx.queueRequestReminder("no-progress-finalization:" + iter, reminder);
                    ctx.emit(StreamEvent.of("notice", Map.of("kind", "no_progress_finalizing", "reason", reason)));
                    // Preserve the established cap event contract when both guards become true on the same turn.
                    if (capFinalization) {
                        ctx.emit(StreamEvent.of("notice", Map.of("kind", "max_iterations_finalizing",
                            "graceRemaining", state.loopBound - iter)));
                    }
                } else if (capFinalization && state.firedFinalizationWarnings.add(iter)) {
                    int graceRemaining = state.loopBound - iter;
                    String reminder = "[system_reminder] max_iterations work cap reached. Do not call tools. "
                        + "Based only on the existing conversation and tool results, provide the best current "
                        + "answer now. Include what was completed, what remains uncertain or incomplete, and "
                        + "recommended next steps. Finalization grace iterations remaining: " + graceRemaining + ".";
                    ctx.queueRequestReminder("max-iterations-finalization:" + iter, reminder);
                    ctx.emit(StreamEvent.of("notice",
                        Map.of("kind", "max_iterations_finalizing", "graceRemaining", graceRemaining)));
                }

                // Check the complete pending request, including the current input, fixed rules, reminders and tools.
                // This also gives text-only conversations the soft door, without summarising after an idle reply.
                ctx.setRequestToolDefinitions(finalizationTurn ? List.of()
                    : toolRegistry.definitionsFor(allowedTools).stream().map(ToolDefinition::toApi).toList());
                if (historyContext != null) historyContext.refreshRequestState(ctx, runId);
                boolean compacted = summariser != null && summariser.beforeRequest(ctx);
                if (historyContext != null) historyContext.recall(ctx, runId);
                if (summariser != null) compacted |= summariser.enforceHardCeiling(ctx);
                if (compacted) ctx.emit(StreamEvent.of("notice", Map.of("kind", "compressed", "reason", "request_watermark")));
                // Evaluate compaction pressure only after checking the complete tool-capable request. A prior
                // handoff can become obsolete after truncation, a model switch, or a smaller tool/reminder payload.
                state.compressionFinalization = summariser != null
                    && summariser.consumeFinalizationRequest(ctx, state.compressionFinalization);
                if (state.compressionFinalization) {
                    if (!finalizationTurn) {
                        checkpointTurn = false;
                        finalizationTurn = true;
                        ctx.setRequestToolDefinitions(List.of());
                        ctx.queueRequestReminder("compression-finalization:" + iter,
                            "History compaction could not create safe working headroom. Do not call tools. "
                                + "Return a concise continuation summary with the current objective, completed work, "
                                + "evidence and unresolved next steps. Do not claim unfinished work is complete.");
                    }
                }
                ModelProvider.ChatRequest projectedRequest = ctx.getContextRequestProjection().get();
                List<ChatMessage> requestMessages = projectedRequest.getMessages();
                ctx.drainRequestReminders();
                if (!budget.tryAcquireModelCall()) {
                    ctx.emit(StreamEvent.of("error", Map.of("reason", "budget_exhausted",
                        "detail", budget.getExhaustionReason())));
                    break;
                }
                var turn = modelTurns.prepare(ctx, state, runId, iter, finalizationTurn, allowedTools, projectedRequest, agentImages, contextAdapter);
                ModelProvider.ChatRequest req = turn.request();
                boolean messageEnded = false;
                try {
                    turn.stream();
                    messageEnded = true;
                } catch (RuntimeException streamErr) {
                    ctx.setLastTaskRequest(null);
                    // B9: detect token-limit / context-overflow and recover by force-compressing then
                    // retrying the SAME iteration. The provider's typed code ("context_length_exceeded")
                    // is the authoritative signal; the string heuristics remain only as a fallback for
                    // upstreams that don't surface the typed code.
                    boolean tokenOverflow = isContextOverflow(streamErr);
                    if (tokenOverflow && summariser != null && turn.streamedSoFar.length() == 0
                        && state.tokenRecoveryAttempts < AgentStepState.MAX_TOKEN_RECOVERY) {
                        log.warn("Token-limit error detected; force-compressing and retrying ({}/{}): {}",
                            state.tokenRecoveryAttempts + 1, AgentStepState.MAX_TOKEN_RECOVERY, streamErr.getMessage());
                        int beforeChars = totalChars(thread);
                        boolean compressed = summariser.forceCompressForOverflow(ctx);
                        int afterChars = totalChars(thread);
                        if (compressed && afterChars < beforeChars) {
                            state.tokenRecoveryAttempts++;
                            ctx.emit(StreamEvent.of("notice",
                                Map.of("kind", "compressed", "reason", "token_limit_recovery", "beforeChars",
                                    beforeChars, "afterChars", afterChars, "attempt", state.tokenRecoveryAttempts)));
                            // Re-run the SAME logical iteration with the compressed history. The
                            // for-loop's iter-- replays this step; iterations are bounded per-agent
                            // by loopBound (no shared slot to release).
                            iter--; // retry the same iteration with the compressed history
                            continue;
                        }
                        // Compression no-op: another retry will hit the same error. Surface a typed event
                        // so the UI can render a useful message instead of the raw provider string.
                        log.error("Token-limit unrecoverable: compression did not shrink history ({} -> {} chars)",
                            beforeChars, afterChars);
                        ctx.emit(StreamEvent.of("error",
                            Map.of("reason", "token_limit_unrecoverable", "message",
                                "Context exceeds model window and cannot be compressed further; "
                                    + "start a new thread or remove large attachments.",
                                "providerMessage", String.valueOf(streamErr.getMessage()))));
                        break;
                    }
                    // Persist whatever the user saw, so the saved history matches the UI.
                    log.warn("Provider stream failed mid-message: {}", streamErr.getMessage());
                    // Transient-error recovery: a TCP reset / read timeout / 502 from the provider
                    // before any user-visible content has been emitted is almost always a network
                    // hiccup. Silently retry the SAME iteration once instead of breaking the loop
                    // and surfacing a scary "[stream interrupted]" marker to the user. Only retry
                    // when nothing has been streamed yet (otherwise we'd produce a duplicate prefix).
                    if (isTransientStreamError(streamErr) && turn.streamedSoFar.length() == 0
                        && state.transientRetryAttempts < AgentStepState.MAX_TRANSIENT_RETRY && !ctx.isCancelled()) {
                        state.transientRetryAttempts++;
                        log.info("Transient stream error — silently retrying iteration {} ({}/{})", iter,
                            state.transientRetryAttempts, AgentStepState.MAX_TRANSIENT_RETRY);
                        // Don't even emit a notice: from the user's perspective nothing visible
                        // happened yet, so a transparent retry is the friendliest thing we can do.
                        // iter-- replays the same logical step; iterations are bounded per-agent by
                        // loopBound (no shared slot to release).
                        iter--;
                        continue;
                    }
                    if (turn.streamedSoFar.length() > 0) {
                        // Cap the embedded error string: some providers serialise huge JSON payloads
                        // into the exception message (we've seen >10 KB), which then become part of
                        // the persisted assistant message AND get re-fed into every subsequent prompt
                        // \u2014 wasting tokens and degrading the model's focus.
                        String em = String.valueOf(streamErr.getMessage());
                        if (em.length() > 256) {
                            em = em.substring(0, 256) + "\u2026(truncated)";
                        }
                        // Prefer the provider's validated visible content when an
                        // interrupted message_end was captured before the throw. AgentLoop
                        // intentionally does NOT forward message_end to ctx.emit on either the
                        // normal or interrupted path — the SSE contract is text_delta + done,
                        // with message_end consumed server-side only to derive assistantText /
                        // payload for persistence. Executable tool calls are deliberately discarded: without a
                        // successful provider terminal state they are not authorised, and persisting them without
                        // matching tool results would create an orphan assistant tool-call turn on the next request.
                        if (turn.interrupted.get()) {
                            String finalContent = turn.assistantText.get() == null || turn.assistantText.get().isEmpty()
                                ? turn.streamedSoFar.toString() : turn.assistantText.get();
                            String finalReasoning = firstNonBlank(turn.assistantReasoning.get(), turn.reasoningSoFar.toString());
                            thread.getMessages()
                                .add(ChatMessage.builder().role("assistant")
                                    .content(finalContent + "\n\n[stream interrupted: " + em + "]")
                                    .reasoning(blankToNull(finalReasoning))
                                    .reasoningProvider(turn.assistantReasoningProvider.get()).build());
                        } else {
                            thread.getMessages()
                                .add(ChatMessage.builder().role("assistant")
                                    .content(turn.streamedSoFar + "\n\n[stream interrupted: " + em + "]")
                                    .reasoning(blankToNull(turn.reasoningSoFar.toString()))
                                    .reasoningProvider(turn.assistantReasoningProvider.get()).build());
                        }
                    } else if (turn.interrupted.get() && !turn.toolCalls.get().isEmpty()) {
                        // Preserve an audit-visible interruption marker, never the uncommitted calls themselves.
                        String em = String.valueOf(streamErr.getMessage());
                        if (em.length() > 256) {
                            em = em.substring(0, 256) + "\u2026(truncated)";
                        }
                        thread.getMessages()
                            .add(ChatMessage.builder().role("assistant").content("[stream interrupted: " + em + "]")
                                .reasoning(
                                    blankToNull(firstNonBlank(turn.assistantReasoning.get(), turn.reasoningSoFar.toString())))
                                .reasoningProvider(turn.assistantReasoningProvider.get()).build());
                    }
                    String errorReason = streamErr instanceof ProviderException providerFailure
                        ? providerFailure.safeToRetry() ? "provider_" + providerFailure.code : "provider_result_unknown"
                        : "agent_error";
                    ctx.emit(StreamEvent.of("error", Map.of("reason", errorReason, "message", String.valueOf(streamErr.getMessage()))));
                    break;
                }
                if (!messageEnded) {
                    break;
                }

                // A StepCancel observed immediately after a complete provider response discards the uncommitted
                // response before any assistant tool-call message reaches history. This is the cleanest safe point:
                // no tool started and therefore no synthetic tool result is required. Pause intentionally continues
                // far enough to commit a completed text response, and, when calls exist, through the whole tool batch.
                RunControlSignal.Decision afterModel = ctx.controlDecision();
                if (afterModel == RunControlSignal.Decision.RUN_CANCEL) {
                    break;
                }
                if (afterModel == RunControlSignal.Decision.STEP_CANCEL) {
                    AgentStepState.acknowledgeControlCheckpoint(ctx, afterModel, "MODEL");
                    break;
                }
                // Build assistant messages: first a standalone reasoning block, then the content/tool message.
                String reasoning = firstNonBlank(turn.assistantReasoning.get(), turn.reasoningSoFar.toString());
                String content = firstNonBlank(turn.assistantText.get(), turn.streamedSoFar.toString());
                ChatMessage reasoningBlock = null;
                // Persist the reasoning block when there is visible thinking text OR an opaque
                // reasoning-continuation token to replay next turn. OpenAI Responses can return
                // encrypted reasoning items with an empty/auto summary — no visible text, but a
                // token that MUST be replayed before the next tool call. Gating purely on
                // hasText(reasoning) would silently drop that token and break reasoning continuity.
                if (hasText(reasoning) || hasText(turn.assistantReasoningToken.get())) {
                    reasoningBlock =
                        ChatMessage.builder().role("assistant").content("").reasoning(blankToNull(reasoning))
                            .reasoningBlock(true).reasoningProvider(turn.assistantReasoningProvider.get())
                            .reasoningToken(turn.assistantReasoningToken.get()).build();
                    thread.getMessages().add(reasoningBlock);
                }
                ChatMessage assistant = null;
                if (hasText(content) || !turn.toolCalls.get().isEmpty() || hasText(turn.assistantResponseOutputItems.get())) {
                    assistant = ChatMessage.builder().role("assistant").content(content)
                        .toolCalls(turn.toolCalls.get().isEmpty() ? null : turn.toolCalls.get())
                        .responseOutputProvider(turn.assistantResponseOutputProvider.get())
                        .responseOutputItems(turn.assistantResponseOutputItems.get()).build();
                    thread.getMessages().add(assistant);
                    if (turn.toolCalls.get().isEmpty() && hasText(content)) ctx.setStepAnswer(assistant);
                }
                // Keep an immutable-by-copy view of what the provider actually returned. Middleware receives a
                // separate copy and may suppress or rewrite calls; comparing against this snapshot later is what lets
                // us invalidate opaque reasoning state even when native output metadata was omitted by a size/safety
                // cap.
                List<ToolCall> providerToolCalls = snapshotToolCalls(turn.toolCalls.get());
                ctx.setLastToolCalls(snapshotToolCalls(turn.toolCalls.get()));
                // Forensic audit trail — captured BEFORE chain.afterLlm and tool execution so that
                // any subsequent middleware mutation (summariser rewrite, hook rewrite) cannot rewrite
                // history in the audit copy. Best-effort + async; never blocks the loop.
                String auditProvider = ctx.getLastProvider() != null ? ctx.getLastProvider()
                    : router.defaultProviderName().orElse(null);
                if (reasoningBlock != null) {
                    auditLog.recordAssistant(thread.getId(), iter, thread.getModel(), auditProvider, reasoningBlock);
                }
                if (assistant != null) {
                    auditLog.recordAssistant(thread.getId(), iter, thread.getModel(), auditProvider, assistant);
                }

                chain.afterLlm(ctx);
                // Middleware (e.g. SubagentLimitMiddleware) may have mutated ctx.lastToolCalls
                // — keep the persisted assistant message in lock-step so audit / history /
                // snapshots reflect what was actually executed, and so the next provider call
                // doesn't see orphaned tool_calls referenced by tool_result messages later on.
                List<ToolCall> effectiveCalls = ctx.getLastToolCalls();
                boolean suppressedFinalizationToolCalls = false;
                if (finalizationTurn && effectiveCalls != null && !effectiveCalls.isEmpty()) {
                    log.warn("Suppressing {} tool call(s) returned during no-tool {} turn (thread={}, iter={})",
                        effectiveCalls.size(), checkpointTurn ? "checkpoint" : "finalization", thread.getId(), iter);
                    String suppressionKind = checkpointTurn ? "no_progress_checkpoint_tool_calls_suppressed"
                        : state.noProgressFinalization ? "no_progress_finalization_tool_calls_suppressed"
                        : state.compressionFinalization ? "compression_finalization_tool_calls_suppressed"
                        : "max_iterations_tool_calls_suppressed";
                    ctx.emit(StreamEvent.of("notice",
                        Map.of("kind", suppressionKind, "count", effectiveCalls.size())));
                    effectiveCalls = List.of();
                    ctx.setLastToolCalls(new ArrayList<>());
                    suppressedFinalizationToolCalls = true;
                }
                if (assistant != null) {
                    assistant.setToolCalls(
                        effectiveCalls == null || effectiveCalls.isEmpty() ? null : new ArrayList<>(effectiveCalls));
                    // Middleware/finalization may suppress or rewrite calls after the provider response was captured.
                    // Raw replay and opaque reasoning state are valid only while the provider's original function-call
                    // set still matches what we actually execute and persist. The direct snapshot comparison also
                    // covers responses whose raw native array was safely omitted because it exceeded a metadata cap.
                    if (!sameToolCalls(providerToolCalls, effectiveCalls)
                        || !NativeResponseReplay.matchesTools(assistant.getResponseOutputProvider(),
                            assistant.getResponseOutputItems(), effectiveCalls)) {
                        assistant.setResponseOutputProvider(null);
                        assistant.setResponseOutputItems(null);
                        // Opaque reasoning state belongs to the original native call set. It is unsafe to replay next
                        // to middleware-rewritten calls even when the visible reasoning summary remains useful.
                        if (reasoningBlock != null) {
                            reasoningBlock.setReasoningProvider(null);
                            reasoningBlock.setReasoningToken(null);
                            if (!hasText(reasoningBlock.getReasoning())) {
                                thread.getMessages().remove(reasoningBlock);
                            }
                        }
                    }
                }
                // A no-tool checkpoint/finalization can receive reasoning plus function calls but no visible answer.
                // Once those calls are suppressed, the ordinary assistant message becomes structurally empty. Keeping
                // it after the standalone reasoning block creates an invalid provider history on the next request
                // (OpenAI-compatible APIs reject it with "assistant must not be empty"). Remove that shell
                // immediately; the separate reasoning block remains available for providers that can replay it.
                if (assistant != null && !hasText(assistant.getContent())
                    && (assistant.getToolCalls() == null || assistant.getToolCalls().isEmpty())
                    && !hasText(assistant.getResponseOutputItems())) {
                    thread.getMessages().remove(assistant);
                    assistant = null;
                }

                // A control intent can race the post-model checkpoint while middleware is processing the response.
                // Once an assistant tool-call message has been committed, preserve provider history invariants by
                // appending one synthetic result per unstarted call before leaving the loop.
                RunControlSignal.Decision beforeTools = ctx.isCancelled()
                    ? RunControlSignal.Decision.RUN_CANCEL : ctx.controlDecision();
                if (!budget.checkLimits()) {
                    if (effectiveCalls != null && !effectiveCalls.isEmpty()) {
                        appendUnstartedControlResults(ctx, thread, assistant, reasoningBlock, effectiveCalls,
                            RunControlSignal.Decision.RUN_CANCEL);
                        chain.afterTools(ctx);
                    }
                    ctx.emit(StreamEvent.of("error", Map.of("reason", "budget_exhausted",
                        "detail", budget.getExhaustionReason())));
                    break;
                }
                if (beforeTools == RunControlSignal.Decision.RUN_CANCEL
                    || beforeTools == RunControlSignal.Decision.STEP_CANCEL) {
                    if (effectiveCalls != null && !effectiveCalls.isEmpty()) {
                        appendUnstartedControlResults(ctx, thread, assistant, reasoningBlock, effectiveCalls,
                            beforeTools);
                        chain.afterTools(ctx);
                    }
                    if (beforeTools == RunControlSignal.Decision.STEP_CANCEL) {
                        AgentStepState.acknowledgeControlCheckpoint(ctx, beforeTools, "BEFORE_TOOLS");
                    }
                    break;
                }
                if (beforeTools == RunControlSignal.Decision.PAUSE
                    && (effectiveCalls == null || effectiveCalls.isEmpty())) {
                    AgentStepState.acknowledgeControlCheckpoint(ctx, beforeTools, "BEFORE_TOOLS");
                    break;
                }

                if (thread.getSubagentDepth() > 0 && runInputs.hasPendingSteering(runId)) {
                    if (effectiveCalls != null && !effectiveCalls.isEmpty()) {
                        appendUnstartedSteeringResults(ctx, thread, assistant, reasoningBlock, effectiveCalls);
                        chain.afterTools(ctx);
                    }
                    ctx.setStopReason(StepResult.Reason.SUPERSEDED);
                    ctx.emit(StreamEvent.of("subagent_interrupted", Map.of("reason", "parent_steering",
                        "phase", "BEFORE_TOOLS", "iteration", iter)));
                    break;
                }
                if (thread.getSubagentDepth() == 0) {
                    final List<ToolCall> steeringCalls = effectiveCalls;
                    final ChatMessage steeringAssistant = assistant;
                    final ChatMessage steeringReasoningBlock = reasoningBlock;
                    RunInputCheckpoint.ApplyResult steering = runInputs.applySteering(runId, thread,
                        "BEFORE_TOOLS:" + iter, ctx::emit, () -> !ctx.isCancelled()
                            && ctx.controlDecision() != RunControlSignal.Decision.RUN_CANCEL, () -> {
                                if (steeringCalls != null && !steeringCalls.isEmpty()) {
                                    try {
                                        appendUnstartedSteeringResults(ctx, thread, steeringAssistant,
                                            steeringReasoningBlock, steeringCalls);
                                        chain.afterTools(ctx);
                                    } catch (Exception failure) {
                                        throw new IllegalStateException("failed to supersede pre-steering tool plan",
                                            failure);
                                    }
                                }
                            });
                    if (steering.applied()) {
                        ctx.clearRequiredInput();
                        state.steeringApplied();
                        iter--;
                        continue;
                    }
                }

                if (effectiveCalls == null || effectiveCalls.isEmpty()) {
                    // A progress checkpoint is a visible continuation artifact, not hidden chain-of-thought.
                    // Reasoning-only output must therefore retry rather than silently resuming tool work.
                    if (checkpointTurn && hasText(content)) {
                        if (state.runtimeCheckpoint && content.strip().matches("(?s).*SUBTASK_STATUS: COMPLETE$")) break;
                        boolean completedRuntimeCheckpoint = state.runtimeCheckpoint;
                        state.noProgressCheckpoint = false;
                        state.noProgressCheckpointAttempts = 0;
                        if (!state.runtimeCheckpoint) state.noProgressGuard.checkpointCompleted();
                        state.runtimeCheckpoint = false;
                        ctx.queueRequestReminder("no-progress-resume:" + iter,
                            "Progress checkpoint recorded. Resume with the next concrete action you "
                                + "identified. Reuse prior findings; do not restart the same read/search cycle unless "
                                + "new evidence requires it.");
                        ctx.emit(StreamEvent.of("notice", Map.of("kind", completedRuntimeCheckpoint
                            ? "runtime_checkpoint_completed" : "no_progress_checkpoint_completed",
                            "policy", "resume_tools")));
                        continue;
                    }
                    if (checkpointTurn) {
                        state.noProgressCheckpointAttempts++;
                        if (state.noProgressCheckpointAttempts >= 2) {
                            state.noProgressCheckpoint = false;
                            state.noProgressFinalization = true;
                            state.noProgressFinalizationAttempts = 0;
                            ctx.emit(StreamEvent.of("notice", Map.of("kind", "no_progress_checkpoint_failed",
                                "policy", "finalize_without_tools")));
                        }
                    }
                    if (finalizationTurn && !hasText(content)) {
                        if (runtimeFinalization && ++state.runtimeFinalizationAttempts >= 2) {
                            ctx.emit(StreamEvent.of("error", Map.of("reason", "runtime_finalization",
                                "message", "Execution time exhausted without a visible handoff")));
                            break;
                        }
                        if (state.noProgressFinalization) {
                            state.noProgressFinalizationAttempts++;
                            int allowedAttempts = Math.max(1, state.finalizationGrace);
                            if (state.noProgressFinalizationAttempts >= allowedAttempts) {
                                ctx.emit(StreamEvent.of("error", Map.of(
                                    "reason", "no_progress_finalization",
                                    "message", "Model did not produce a visible final answer after recurring tool "
                                        + "work was stopped",
                                    "attempts", state.noProgressFinalizationAttempts)));
                                break;
                            }
                        }
                        if (iter == state.loopBound - 1) {
                            lifecycle.emitMaxIterationsExhausted(ctx, thread, state.rawCap);
                            break;
                        }
                        String retryKind = checkpointTurn
                            ? suppressedFinalizationToolCalls ? "no_progress_checkpoint_retry"
                                : "no_progress_empty_checkpoint_retry"
                            : state.noProgressFinalization ? "no_progress_finalization_retry"
                            : state.compressionFinalization ? "compression_finalization_retry"
                            : suppressedFinalizationToolCalls ? "max_iterations_finalization_retry"
                            : "max_iterations_empty_finalization_retry";
                        ctx.emit(StreamEvent.of("notice",
                            Map.of("kind", retryKind)));
                        continue;
                    }
                    // Model is done.
                    if (thread.getId() != null) {
                        todoStore.completeFinalInProgress(thread);
                    }
                    break;
                }

                List<ToolResult> results = toolBatches.execute(ctx, toolCtx, execution, runId, iter,
                    state.unlimited ? Integer.MAX_VALUE : state.rawCap - iter, req, agentImages, executionSearch);

                // Tools are not interrupted by StepCancel/Pause after they have started: their actual results are
                // first persisted and paired with the assistant calls, then the control is acknowledged here.
                RunControlSignal.Decision afterTools = ctx.controlDecision();
                if (afterTools == RunControlSignal.Decision.RUN_CANCEL) {
                    break;
                }
                if (afterTools == RunControlSignal.Decision.PAUSE
                    || afterTools == RunControlSignal.Decision.STEP_CANCEL) {
                    AgentStepState.acknowledgeControlCheckpoint(ctx, afterTools, "AFTER_TOOLS");
                    break;
                }

                if (thread.getSubagentDepth() > 0 && runInputs.hasPendingSteering(runId)) {
                    ctx.setStopReason(StepResult.Reason.SUPERSEDED);
                    ctx.emit(StreamEvent.of("subagent_interrupted", Map.of("reason", "parent_steering",
                        "phase", "AFTER_TOOLS", "iteration", iter)));
                    break;
                }
                if (thread.getSubagentDepth() == 0) {
                    RunInputCheckpoint.ApplyResult steering = runInputs.applySteering(runId, thread,
                        "AFTER_TOOLS:" + iter, ctx::emit, () -> !ctx.isCancelled()
                            && ctx.controlDecision() != RunControlSignal.Decision.RUN_CANCEL);
                    if (steering.applied()) {
                        ctx.clearRequiredInput();
                        state.steeringApplied();
                        continue;
                    }
                }

                if (ctx.getStopReason() == StepResult.Reason.NEEDS_INPUT) break;

                NoProgressGuard.Observation noProgress = state.noProgressGuard.observe(ctx.getLastToolCalls(), results);
                if (noProgress.action() == NoProgressGuard.Action.CHECKPOINT) {
                    state.noProgressCheckpoint = true;
                    state.runtimeCheckpoint = false;
                    state.noProgressCheckpointAttempts = 0;
                    ctx.emit(StreamEvent.of("notice", Map.of("kind", "no_progress_detected", "repetitions",
                        noProgress.repetitions(), "policy", "checkpoint_then_resume")));
                } else if (noProgress.action() == NoProgressGuard.Action.FINALIZE) {
                    state.noProgressCheckpoint = false;
                    state.runtimeCheckpoint = false;
                    state.noProgressFinalization = true;
                    state.noProgressFinalizationAttempts = 0;
                    ctx.emit(StreamEvent.of("notice", Map.of("kind", "no_progress_detected", "repetitions",
                        noProgress.repetitions(), "policy", "finalize_after_checkpoint")));
                }

                if (!state.unlimited && iter == state.loopBound - 1) {
                    lifecycle.emitMaxIterationsExhausted(ctx, thread, state.rawCap);
                    break;
                }
            }
        } catch (Exception e) {
            lifecycle.failed(ctx, e);
        } finally {
            lifecycle.finish(ctx);
        }
        return lifecycle.result(ctx, inheritedRunId, execution, tokensBefore);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private void appendUnstartedControlResults(AgentCtx ctx, ConversationThread thread, ChatMessage assistant,
        ChatMessage reasoningBlock, List<ToolCall> calls, RunControlSignal.Decision decision) throws Exception {
        String code = decision == RunControlSignal.Decision.RUN_CANCEL
            ? "cancelled_before_tool_start" : "superseded_by_step_cancel";
        String message = decision == RunControlSignal.Decision.RUN_CANCEL
            ? "Tool call was not started because the run was cancelled."
            : "Tool call was not started because the current step was cancelled.";
        appendUnstartedResults(ctx, thread, assistant, reasoningBlock, calls, code,
            decision == RunControlSignal.Decision.RUN_CANCEL ? "RUN_CANCEL" : "STEP_CANCEL", message);
    }

    private void appendUnstartedSteeringResults(AgentCtx ctx, ConversationThread thread, ChatMessage assistant,
        ChatMessage reasoningBlock, List<ToolCall> calls) throws Exception {
        appendUnstartedResults(ctx, thread, assistant, reasoningBlock, calls, "superseded_by_user_steer", "STEER",
            "Tool call was not started because new user steering superseded the unfinished plan.");
    }

    private void appendUnstartedResults(AgentCtx ctx, ConversationThread thread, ChatMessage assistant,
        ChatMessage reasoningBlock, List<ToolCall> calls, String code, String control, String message) throws Exception {
        List<ToolResult> synthetic = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            String content = M.writeValueAsString(Map.of(
                "error", code,
                "control", control,
                "tool", call.getName() == null ? "" : call.getName(),
                "message", message));
            ToolResult result = ToolResult.builder()
                .callId(call.getId())
                .toolName(call.getName())
                .error(true)
                .content(content)
                .llmContent(content)
                .build();
            synthetic.add(result);
            thread.getMessages().add(ChatMessage.tool(call.getId(), content, true));
        }
        ctx.setLastToolResults(synthetic);
        // The native response array and opaque reasoning continuation describe the provider's original plan to run
        // these calls. They must not be replayed as if that plan were still live after a control superseded it.
        if (assistant != null) {
            assistant.setResponseOutputProvider(null);
            assistant.setResponseOutputItems(null);
        }
        if (reasoningBlock != null) {
            reasoningBlock.setReasoningProvider(null);
            reasoningBlock.setReasoningToken(null);
            if (!hasText(reasoningBlock.getReasoning())) thread.getMessages().remove(reasoningBlock);
        }
        ctx.emit(StreamEvent.of("tool_calls_superseded", Map.of(
            "control", control,
            "reason", code,
            "count", calls.size())));
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }



    private List<ToolCall> snapshotToolCalls(List<ToolCall> calls) {
        if (calls == null || calls.isEmpty()) {
            return List.of();
        }
        List<ToolCall> snapshot = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            if (call == null) {
                snapshot.add(null);
            } else {
                snapshot.add(ToolCall.builder().id(call.getId()).name(call.getName())
                    .arguments(call.getArguments()).build());
            }
        }
        return snapshot;
    }

    private boolean sameToolCalls(List<ToolCall> left, List<ToolCall> right) {
        List<ToolCall> a = left == null ? List.of() : left;
        List<ToolCall> b = right == null ? List.of() : right;
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            ToolCall x = a.get(i);
            ToolCall y = b.get(i);
            if (x == null || y == null) {
                if (x != y) {
                    return false;
                }
                continue;
            }
            if (!Objects.equals(x.getId(), y.getId()) || !Objects.equals(x.getName(), y.getName())
                || !sameJson(x.getArguments(), y.getArguments())) {
                return false;
            }
        }
        return true;
    }

    private boolean sameJson(String left, String right) {
        String a = left == null || left.isBlank() ? "{}" : left;
        String b = right == null || right.isBlank() ? "{}" : right;
        try {
            return Objects.equals(M.readTree(a), M.readTree(b));
        } catch (Exception ignored) {
            return Objects.equals(a, b);
        }
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    /** Sum of approximate provider-context character weights \u2014 cheap proxy for total context size. */
    private static int totalChars(ConversationThread thread) {
        int total = 0;
        for (ChatMessage m : thread.getMessages()) {
            total += MessageBudget.approximateChars(m);
        }
        return total;
    }

    /**
     * Detect a context-overflow / token-limit error from a provider exception. Prefers the typed
     * {@code ProviderException.code} ({@code "context_length_exceeded"}) when present; falls back to substring matching
     * against well-known phrases used by upstreams that don't emit a typed code. Both paths are intentionally cheap and
     * side-effect free.
     *
     * <p>
     * HTTP 400 alone is NOT enough — many providers fold malformed-body / bad-tool-schema / model-unavailable errors
     * into 400 too, and treating them as overflow would trigger a useless "compress and retry" cycle. We therefore
     * require the message text to also contain a known overflow phrase before accepting a 400.
     */
    private static boolean isContextOverflow(RuntimeException streamErr) {
        String emsg = String.valueOf(streamErr.getMessage()).toLowerCase(Locale.ROOT);
        boolean phraseMatch = emsg.contains("maximum context") || emsg.contains("context length")
            || emsg.contains("context_length_exceeded") || emsg.contains("too many tokens")
            || emsg.contains("prompt is too long") || emsg.contains("reduce the length");
        if (streamErr instanceof ProviderException pe && pe.code != null) {
            String c = pe.code.toLowerCase(Locale.ROOT);
            if (c.contains("context_length_exceeded") || c.contains("context_length")) {
                return true;
            }
            // HTTP 400: only accept as overflow when the body text also matches a known phrase.
            // Stops malformed-body 400s from triggering a doomed compress+retry loop.
            if (c.equals("400")) {
                return phraseMatch;
            }
        }
        return phraseMatch;
    }

    /**
     * Detect a transient stream error that is safe to retry once: TCP reset, brief 5xx, read-timeout, EOF before
     * message_end. Distinct from {@link #isContextOverflow} (which is a permanent client-side error) and from
     * cancellation (which must propagate).
     *
     * <p>
     * The signal sources are:
     * <ul>
     * <li>typed {@code ProviderException.code} of {@code "network" | "timeout" | "5xx"}</li>
     * <li>fallback substring match for upstreams that don't carry a typed code</li>
     * </ul>
     * Cancellation ({@code code="cancelled"}) is explicitly excluded so the loop honours STOP.
     */
    private static boolean isTransientStreamError(RuntimeException streamErr) {
        if (streamErr instanceof ProviderException pe) {
            if (!pe.safeToRetry()) return false;
            String c = pe.code == null ? "" : pe.code.toLowerCase(Locale.ROOT);
            if ("cancelled".equals(c) || "agent_oversize".equals(c) || "parse".equals(c)) {
                return false;
            }
            if ("network".equals(c) || "timeout".equals(c)) {
                return true;
            }
            // 5xx
            if (c.length() == 3 && c.startsWith("5")) {
                return true;
            }
        }
        // Unclassified socket failures carry no proof that the upstream did not accept the request.
        return false;
    }
}
