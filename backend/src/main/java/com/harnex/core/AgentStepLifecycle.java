package com.harnex.core;

import java.util.*;

import com.harnex.memory.CoreMemory;
import com.harnex.middleware.SensitiveDataMiddleware;
import com.harnex.middleware.MiddlewareChain;
import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.run.RunControlSignal;
import com.harnex.session.SessionStore;

import lombok.extern.slf4j.Slf4j;

/** Failure reporting and the final control/persistence barrier of an Agent step. */
@Slf4j
final class AgentStepLifecycle {
    private final MiddlewareChain chain;
    private final SessionStore sessions;
    private final CoreMemory coreMemory;
    private final ThreadExecutionGuard executionGuard;
    private final SensitiveDataMiddleware sensitiveData;
    AgentStepLifecycle(MiddlewareChain chain, SessionStore sessions, CoreMemory coreMemory,
        ThreadExecutionGuard executionGuard, SensitiveDataMiddleware sensitiveData) {
        this.chain = chain; this.sessions = sessions; this.coreMemory = coreMemory;
        this.executionGuard = executionGuard; this.sensitiveData = sensitiveData;
    }
    void failed(AgentCtx ctx, Exception e) {
        ConversationThread thread = ctx.getThread();
        log.error("Agent loop failed", e);
        chain.onError(ctx, e);
        ctx.emit(StreamEvent.of("error", Map.of("message", String.valueOf(e.getMessage()))));
        // Record the failure so future runs benefit from a hint about what tends to break.
        // Best-effort — never let a memory-write swallow the user-visible error frame above
        // and never let it block the `finally` cleanup.
        try {
            String lastTool = "";
            if (ctx.getLastToolCalls() != null && !ctx.getLastToolCalls().isEmpty()) {
                var tc = ctx.getLastToolCalls().get(ctx.getLastToolCalls().size() - 1);
                lastTool = tc.getName() == null ? "" : tc.getName();
            }
            // Provider/middleware exceptions occasionally embed API keys or PII inside their
            // message text — scrub before the lesson hits disk and gets re-injected into every
            // future system prompt. No-op when sensitiveData is null or both redact flags are off.
            String lesson = String.format(
                "agent_loop_error on thread=%s model=%s lastTool=%s exceptionClass=%s message=%s", thread.getId(),
                thread.getModel() == null ? "" : thread.getModel(), lastTool, e.getClass().getSimpleName(),
                e.getMessage() == null ? "" : e.getMessage().replaceAll("\\s+", " "));
            if (sensitiveData != null) {
                lesson = sensitiveData.redactToolContent(lesson);
            }
            coreMemory.appendLesson(lesson);
        } catch (Exception memEx) {
            log.debug("appendLesson(agent_loop_error) failed: {}", memEx.getMessage());
        }

    }
    void finish(AgentCtx ctx) {
        ConversationThread thread = ctx.getThread();
        // Clear the skillDirective marker so it does not leak into subsequent runs on the same thread.
        thread.getState().getExtras().remove("skillDirective");
        // Clear any lingering interrupt set by ctx.cancel() so the pool worker that runs next
        // is not poisoned. Idempotent: noop when no interrupt is pending.
        Thread.interrupted();
        try {
            chain.after(ctx);
        } catch (Exception e) {
            log.warn("chain.after failed: {}", e.getMessage());
        }
        // Final race barrier: a Pause/StepCancel arriving after the last loop checkpoint but before persistence
        // still owns this step. Once acknowledged, close the step so later non-terminal controls cannot reopen a
        // naturally completed Chat run during the narrow save/done/lease-close window.
        if (!ctx.isPauseAcknowledged() && !ctx.isStepCancelAcknowledged()) {
            RunControlSignal.Decision finalControl = ctx.controlDecision();
            if (finalControl == RunControlSignal.Decision.PAUSE
                || finalControl == RunControlSignal.Decision.STEP_CANCEL) {
                AgentStepState.acknowledgeControlCheckpoint(ctx, finalControl, "CHECKPOINT");
            }
        }
        ctx.closeControlStep();
        // Note: success-path lesson auto-write was removed — low signal-to-noise (a flat
        // "task_completed iters=N firstUser=..." line offered no actionable hint to future runs
        // and consumed prompt budget on every injection). Deliberate cross-thread learnings
        // are now exclusively driven by the `lesson_record` tool (model self-curation) and the
        // failure paths above (max_iterations / agent_loop_error), which carry real diagnostic
        // value. See LESSONS-design notes for rationale and the planned retrieval-based
        // injection follow-up.
        // Persist the step payload before returning. A failure is part of the typed result;
        // the host owns the root status and done frame.
        // Note: the tombstone check that used to live here is now enforced ATOMICALLY inside
        // {@code FtsSessionStore.save} under the same per-thread lock as {@code delete},
        // closing the previous check-then-save race window. We still log a hint when a run
        // ends on a tombstoned thread so operators can correlate "deleted mid-run" with the
        // resulting silent skip.
        try {
            if (executionGuard != null && executionGuard.isTombstoned(thread.getId())) {
                log.info("Thread {} was tombstoned during run — store.save will be a no-op", thread.getId());
            }
            sessions.save(thread);
            ctx.setResultPersisted(true);
        } catch (Exception e) {
            log.error("sessions.save failed for thread {}: {}", thread.getId(), e.getMessage(), e);
            ctx.emit(StreamEvent.of("error",
                Map.of("reason", "persist_failed", "message", String.valueOf(e.getMessage()))));
        }
        // The execution host owns root completion after this persisted result returns.
        ctx.complete();
        Thread.interrupted();

    }
    StepResult result(AgentCtx ctx, String inheritedRunId, AgentExecutionContext execution, long tokensBefore) {
        if (sensitiveData != null && ctx.getStopDetail() != null) {
            ctx.setStopDetail(sensitiveData.redactToolContent(ctx.getStopDetail()));
        }
        return ctx.result(inheritedRunId, execution.stepId(), tokensBefore);

    }
    void emitMaxIterationsExhausted(AgentCtx ctx, ConversationThread thread, int rawCap) {
        ctx.emit(StreamEvent.of("error", Map.of("reason", "max_iterations")));
        // Record the failure to LESSONS.md so future runs see a hint about which
        // tool sequences tend to exhaust the iteration budget. Best-effort — never
        // let a memory write swallow the user-visible error frame above.
        try {
            String lastTool = "";
            if (ctx.getLastToolCalls() != null && !ctx.getLastToolCalls().isEmpty()) {
                var tc = ctx.getLastToolCalls().get(ctx.getLastToolCalls().size() - 1);
                lastTool = tc.getName() == null ? "" : tc.getName();
            }
            // Redact secrets/PII before persisting: lastTool name is safe but we keep the
            // pipe consistent with the other appendLesson site below where the exception
            // message can carry leaked credentials from a misbehaving provider response.
            String lesson = String.format(
                "max_iterations(%d) hit on thread=%s model=%s lastTool=%s — consider raising the cap, "
                    + "splitting the task, or steering the agent away from this loop.",
                rawCap, thread.getId(), thread.getModel() == null ? "" : thread.getModel(), lastTool);
            if (sensitiveData != null) {
                lesson = sensitiveData.redactToolContent(lesson);
            }
            coreMemory.appendLesson(lesson);
        } catch (Exception memEx) {
            log.debug("appendLesson(max_iterations) failed: {}", memEx.getMessage());
        }
    }
}
