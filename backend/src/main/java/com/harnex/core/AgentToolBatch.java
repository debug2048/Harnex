package com.harnex.core;
import com.harnex.snapshot.SnapshotCaptureContext;
import com.harnex.snapshot.SnapshotModels;

import java.util.*;

import com.harnex.conversation.AgentExecutionSearch;
import com.harnex.image.AgentImageService;
import com.harnex.middleware.SensitiveDataMiddleware;
import com.harnex.tool.ToolCallClassifier;
import com.harnex.middleware.MiddlewareChain;
import com.harnex.model.ChatMessage;
import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.model.ToolCall;
import com.harnex.provider.ModelProvider;
import com.harnex.snapshot.SnapshotService;
import com.harnex.tool.*;
import com.harnex.tool.ToolCallSummary;

/** One ordered tool batch, including restore-point coverage and safe public/persisted result views. */
final class AgentToolBatch {
    private final ToolRegistry toolRegistry;
    private final ParallelToolExecutor toolExecutor;
    private final SnapshotService snapshots;
    private final SensitiveDataMiddleware sensitiveData;
    private final MiddlewareChain chain;
    AgentToolBatch(ToolRegistry toolRegistry, ParallelToolExecutor toolExecutor, SnapshotService snapshots,
        SensitiveDataMiddleware sensitiveData, MiddlewareChain chain) {
        this.toolRegistry = toolRegistry; this.toolExecutor = toolExecutor; this.snapshots = snapshots;
        this.sensitiveData = sensitiveData; this.chain = chain;
    }
    List<ToolResult> execute(AgentCtx ctx, ToolContext toolCtx, AgentExecutionContext execution, String runId, int iter,
        int iterationsRemaining, ModelProvider.ChatRequest req, AgentImageService agentImages, AgentExecutionSearch executionSearch) {
        ConversationThread thread = ctx.getThread();
        var inheritedSnapshotContext = execution.snapshotContext();
        // Publish admission/queue events. `tool_use_start` is emitted by ParallelToolExecutor only when the
        // call actually enters a worker; emitting it for the whole batch here made serial prerequisites look
        // as if they were running alongside later parallel delegations.
        for (ToolCall c : ctx.getLastToolCalls()) {
            ctx.emit(StreamEvent.of("tool_use_queued",
                Map.of("id", c.getId(), "name", c.getName(), "arguments", c.getArguments())));
        }

        // Pre-tool snapshot: conversation state is captured now; file tools attach before-blobs
        // to the same snapshot immediately before each actual write.
        List<ToolCall> snapshotCalls =
            ctx.getLastToolCalls().stream().filter(this::shouldCreateRestorePointFor).toList();
        long restorePointSeq = -1L;
        SnapshotCaptureContext snapshotContext = null;
        toolCtx.setSnapshotContext(null);
        if (inheritedSnapshotContext != null && !snapshotCalls.isEmpty()) {
            snapshotContext = snapshots == null ? null
                : snapshots.beginSubagentPreTool(inheritedSnapshotContext, thread, iter, snapshotCalls);
            restorePointSeq = snapshotContext == null ? -1L : snapshotContext.seq;
            toolCtx.setSnapshotContext(snapshotContext);
        } else if (snapshots != null && !snapshotCalls.isEmpty()) {
            List<String> summaries = ToolCallSummary.forRestorePoints(snapshotCalls);
            snapshotContext = snapshots.beginPreTool(thread, runId, iter, snapshotCalls);
            restorePointSeq = snapshotContext == null ? -1L : snapshotContext.seq;
            toolCtx.setSnapshotContext(snapshotContext);
            if (restorePointSeq > 0) {
                ctx.emit(StreamEvent.of("snapshot",
                    Map.of("seq", restorePointSeq, "kind", "pre_tool", "iter", iter, "tools", summaries,
                        "fileCoverage", "unverified", "fileRestorable", false)));
            }
        }

        // Tell tools how many iterations THIS loop has left (incl. the current one) so a
        // tool that produces a result needing a follow-up turn — chiefly `delegate` — can
        // refuse when the parent has no turn left to consume it. unlimited → MAX_VALUE.
        toolCtx.setIterationsRemaining(iterationsRemaining);
        toolCtx.setAdvertisedTools(req.localToolNames());
        List<ToolResult> results;
        boolean snapshotFinalized = false;
        try {
            results = toolExecutor.executeBatch(ctx.getLastToolCalls(), toolCtx, ctx, result -> {
                Map<String, Object> status = new LinkedHashMap<>();
                status.put("id", result.getCallId() == null ? "" : result.getCallId());
                status.put("name", result.getToolName() == null ? "" : result.getToolName());
                status.put("error", result.isError());
                status.put("durationMs", result.getDurationMs());
                // Cancellation intent lives in AgentCtx/RunControlSignal. Once a tool has returned,
                // clear the wake-up interrupt before publishing its durable result (FileChannel is interruptible).
                if (ctx.isCancelled()) Thread.interrupted();
                ctx.emit(StreamEvent.of("tool_use_status", status));
            });
            if (ctx.isCancelled()) Thread.interrupted();
            ctx.setLastToolResults(results);
            if (snapshots != null && snapshotContext != null && restorePointSeq > 0) {
                snapshots.finalizeCoverage(snapshotContext.rootThreadId, restorePointSeq, results);
                snapshotFinalized = true;
                toolCtx.setSnapshotContext(null);
            }
        } catch (Exception e) {
            if (snapshots != null && snapshotContext != null && restorePointSeq > 0 && !snapshotFinalized) {
                snapshots.finalizeAborted(snapshotContext.rootThreadId, restorePointSeq,
                    "tool_batch_failed:" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
            toolCtx.setSnapshotContext(null);
            throw e;
        }
        if (snapshots != null && snapshotContext != null && restorePointSeq > 0
            && shouldDiscardRestorePoint(snapshotCalls, results)) {
            snapshots.discard(snapshotContext.rootThreadId, restorePointSeq);
        }

        for (ToolResult r : results) {
            // Apply secret/PII redaction BEFORE the SSE emit AND before appending to
            // the thread, so neither the WebUI/TUI live frame nor the persisted/next-
            // turn LLM payload ever sees raw credentials. afterTools below would still
            // re-scrub the appended message, but that's too late for the SSE frame the
            // browser already received — the previous order leaked one frame of raw
            // output before the redactor ran. No-op when both redact flags are off, so
            // free for the default config.
            String rawContent = r.getContent() == null ? "" : r.getContent();
            // When BudgetEnforcer already scrubbed this result (r.isScrubbed()), its content AND
            // llmContent both derive from a single SecretRedactor pass done BEFORE truncation, so
            // re-running redactToolContent here is pure wasted work on an idempotent no-op — skip it.
            // Only budget-BYPASSING results (scrubbed=false: MCP side-channel, executor error stubs)
            // fall through to the redactor, preserving the bypass safety net. BudgetEnforcer runs
            // inside toolExecutor.executeBatch (enforcePerTool per tool + enforceTurn on the batch),
            // which completes BEFORE this loop iterates the SAME ToolResult objects, so the flag is
            // always settled by the time we read it here.
            boolean alreadyScrubbed = r.isScrubbed();
            String safeContent = safeToolView(alreadyScrubbed, rawContent, sensitiveData);
            // LLM / persisted-thread view: the FULL-or-large llmContent produced by
            // BudgetEnforcer, falling back to content when no separate LLM version exists
            // (small result within the per-tool UI cap, or a tool that bypassed the budget
            // path). Same scrubbed-skip rule as the UI view above.
            String rawLlmContent = r.getLlmContent() != null ? r.getLlmContent() : rawContent;
            String safeLlmContent = safeToolView(alreadyScrubbed, rawLlmContent, sensitiveData);
            // Structured side-channel (file diffs and persisted-result references) travels through
            // SSE and the durable tool-detail store, never thread.messages, so model input stays lean.
            // Use a map so we can conditionally include
            // the optional `metadata` key without nulls in the wire payload.
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put("id", r.getCallId() == null ? "" : r.getCallId());
            endData.put("name", r.getToolName() == null ? "" : r.getToolName());
            endData.put("error", r.isError());
            endData.put("content", safeContent);
            endData.put("durationMs", r.getDurationMs());
            if (r.getMetadata() != null && !r.getMetadata().isEmpty() || r.getPersistRef() != null) {
                // The diff side-channel (FileDiffRenderer) ships the raw unified diff
                // in metadata.diff.unifiedDiff so the WebUI can render the patch card.
                // That bypasses the content-redaction above: a write/edit on a file
                // containing api_key=... would scrub the result content but leak the
                // secret inside the diff card. Run the same redactor over the diff
                // body — cheap (only when sensitiveData is wired AND the diff key is
                // present) and the only structured side-channel we currently emit.
                Map<String, Object> meta = new LinkedHashMap<>(r.getMetadata() == null ? Map.of() : r.getMetadata());
                if (r.getPersistRef() != null) {
                    meta.put("resultRef", r.getPersistRef());
                    meta.put("resultThreadId", thread.getId());
                }
                if (sensitiveData != null && meta.get("diff") instanceof Map<?, ?> diffMap) {
                    Object ud = diffMap.get("unifiedDiff");
                    if (ud instanceof String uds && !uds.isEmpty()) {
                        String scrubbed = sensitiveData.redactToolContent(uds);
                        if (!scrubbed.equals(uds)) {
                            Map<String, Object> diffCopy = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> e : diffMap.entrySet()) {
                                diffCopy.put(String.valueOf(e.getKey()), e.getValue());
                            }
                            diffCopy.put("unifiedDiff", scrubbed);
                            Map<String, Object> metaCopy = new LinkedHashMap<>(meta);
                            metaCopy.put("diff", diffCopy);
                            meta = metaCopy;
                        }
                    }
                }
                endData.put("metadata", meta);
            }
            ctx.emit(StreamEvent.of("tool_use_end", endData));
            ChatMessage toolMessage = ChatMessage.tool(r.getCallId(), safeLlmContent, r.isError());
            thread.getMessages().add(toolMessage);
            ctx.getActiveSkills().observeToolResult(r, toolMessage, ctx.getLastToolCalls());
            if (executionSearch != null) {
                var reference = executionSearch.record(toolCtx.getRootThreadId(),runId,execution.stepId(),iter,r,safeLlmContent);
                if (reference != null) toolMessage.setContextSources(List.of(reference));
            }
            if (r.isRequiresInput()) ctx.needsInput(safeLlmContent);
        }

        if (agentImages != null) agentImages.appendInspections(ctx, results);
        chain.afterTools(ctx);

        return results;
    }
    private boolean shouldCreateRestorePointFor(ToolCall call) {
        String name = call == null ? "" : String.valueOf(call.getName());
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.isBlank() || lower.startsWith("memory_") || lower.equals("todo_write") || lower.equals("verify")
            || lower.equals("delegate") || lower.equals("moa")) {
            return false;
        }

        Tool tool = toolRegistry.get(name);
        if (tool == null) {
            return false;
        }
        if (ToolCallClassifier.isReadOnly(tool, call)) {
            return false;
        }
        Set<ToolCapability> caps = tool.capabilities();
        return caps.contains(ToolCapability.WRITES_FILESYSTEM) || caps.contains(ToolCapability.WRITES_NETWORK)
            || caps.contains(ToolCapability.SPAWNS_PROCESS) || caps.contains(ToolCapability.DESTRUCTIVE_IRREVERSIBLE);
    }
    /**
     * Resolve the redaction-safe view of a tool-result string for the main loop's SSE emit + thread append.
     *
     * <p>
     * When {@code scrubbed} is true the string already went through {@link com.harnex.safety.SecretRedactor} inside
     * {@link com.harnex.tool.budget.BudgetEnforcer} (which scrubs the FULL content BEFORE splitting it into the UI
     * preview and the LLM version), so re-running the redactor would only re-scan a payload that has no remaining
     * matches — wasted work. We return it unchanged and rely on the flag as proof of a prior real scrub.
     *
     * <p>
     * When {@code scrubbed} is false the result BYPASSED the budget path (e.g. an MCP side-channel result or an
     * executor-level error stub created outside {@code run(...)}); it has NOT been scrubbed yet, so we run
     * {@code sd.redactToolContent} as the PRIMARY redaction pass. A {@code null} middleware means redaction is not
     * wired at all, matching the pre-optimisation fallback (return the raw string). Package-visible for
     * {@code AgentLoopRedactionSkipTest}.
     */
    static String safeToolView(boolean scrubbed, String raw,
        SensitiveDataMiddleware sd) {
        if (scrubbed || sd == null) {
            return raw;
        }
        return sd.redactToolContent(raw);
    }
    private static boolean shouldDiscardRestorePoint(List<ToolCall> snapshotCalls, List<ToolResult> results) {
        if (snapshotCalls == null || snapshotCalls.isEmpty()) {
            return false;
        }
        Map<String, ToolResult> byCallId = new HashMap<>();
        for (ToolResult result : results == null ? List.<ToolResult>of() : results) {
            if (result.getCallId() != null) {
                byCallId.put(result.getCallId(), result);
            }
        }
        for (ToolCall call : snapshotCalls) {
            if (!canDiscardFailedRestorePointFor(call)) {
                return false;
            }
            ToolResult result = byCallId.get(call.getId());
            if (result == null || !result.isError()) {
                return false;
            }
        }
        return true;
    }
    private static boolean canDiscardFailedRestorePointFor(ToolCall call) {
        String name = call == null || call.getName() == null ? "" : call.getName().toLowerCase(Locale.ROOT);
        return name.equals("file_write") || name.equals("file_edit");
    }
}
