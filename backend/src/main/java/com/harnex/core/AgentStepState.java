package com.harnex.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.run.RunControlSignal;

/** Mutable state of one bounded Agent step; no provider, tool or persistence work lives here. */
final class AgentStepState {
    // Hard cap on token-limit recovery retries within a single run() so a pathological
    // history that compresses by a tiny amount each pass cannot loop forever.
    int tokenRecoveryAttempts = 0;
    static final int MAX_TOKEN_RECOVERY = 2;
    // Hard cap on transient network-error retries within a single run(). A single retry covers
    // the vast majority of real-world hiccups (TCP RST, brief 502, DNS blip) without burning a
    // user's iteration budget on a provider that is genuinely down.
    int transientRetryAttempts = 0;
    static final int MAX_TRANSIENT_RETRY = 1;
    // Latch the approaching-cap warnings (remaining==3 / remaining==1) so a token-limit or
    // transient-network retry — which rewinds with iter-- and re-enters the SAME iteration —
    // cannot inject the same "[system_reminder] N remaining" line twice. Keyed on the
    // remaining-count so each threshold fires at most once per run(), honouring the
    // "fired exactly twice" contract documented at the injection site below.
    Set<Integer> firedIterationWarnings = new HashSet<>();
    Set<Integer> firedFinalizationWarnings = new HashSet<>();
    NoProgressGuard noProgressGuard = new NoProgressGuard();
    boolean noProgressCheckpoint = false;
    boolean runtimeCheckpoint = false;
    int noProgressCheckpointAttempts = 0;
    int runtimeFinalizationAttempts = 0;
    boolean noProgressFinalization = false;
    int noProgressFinalizationAttempts = 0;
    boolean compressionFinalization = false;

    final int rawCap, finalizationGrace, loopBound;
    final boolean unlimited;
    final AtomicReference<String> runProvider, runModel;
    AgentStepState(ConversationThread thread, AgentExecutionOptions options) {
        // Resolve the effective per-agent work-iteration cap for THIS loop. Child-thread overrides remain
        // authoritative. Only a top-level interactive chat receives the additional shorter ceiling; autonomous
        // Goal loops and sub-agents keep their independent general/sub-agent budgets.
        rawCap = options.limits().maxWorkIterations();
        unlimited = rawCap <= 0;
        finalizationGrace = unlimited ? 0 : options.limits().finalizationGraceIterations();
        loopBound = unlimited ? Integer.MAX_VALUE
            : (int)Math.min(Integer.MAX_VALUE, (long)rawCap + finalizationGrace);

        runProvider = new AtomicReference<>(blankToNull(thread.getProvider()));
        runModel = new AtomicReference<>(blankToNull(thread.getModel()));
    }
    void steeringApplied() {
        noProgressGuard.steeringApplied();
        noProgressCheckpoint = false;
        runtimeCheckpoint = false;
        noProgressCheckpointAttempts = 0;
        noProgressFinalization = false;
        noProgressFinalizationAttempts = 0;
        compressionFinalization = false;
    }
    static void acknowledgeControlCheckpoint(AgentCtx ctx, RunControlSignal.Decision decision, String phase) {
        String control;
        if (decision == RunControlSignal.Decision.PAUSE) {
            ctx.acknowledgePause();
            control = "PAUSE";
        } else if (decision == RunControlSignal.Decision.STEP_CANCEL) {
            ctx.acknowledgeStepCancel();
            control = "STEP_CANCEL";
        } else {
            return;
        }
        ctx.emit(StreamEvent.of("run_control_checkpoint",
            Map.of("control", control, "phase", phase, "acknowledged", true)));
    }
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
