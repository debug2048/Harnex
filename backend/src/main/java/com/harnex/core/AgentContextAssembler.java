package com.harnex.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import com.harnex.goal.GoalPromptContext;
import com.harnex.image.AgentImageService;
import com.harnex.middleware.TitleMiddleware;
import com.harnex.middleware.MiddlewareChain;
import com.harnex.model.ChatMessage;
import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.provider.ModelProvider;
import com.harnex.provider.ProviderRouter;
import com.harnex.session.SessionStore;
import com.harnex.tool.*;
import com.harnex.toolset.ToolsetRegistry;
import com.harnex.skill.SkillDirectiveHelper;

import lombok.extern.slf4j.Slf4j;

/** History repair, prompt/tool context and request projection assembly for one step. */
@Slf4j
final class AgentContextAssembler {
    private final PromptBuilder promptBuilder;
    private final MiddlewareChain chain;
    private final SessionStore sessions;
    private final ToolsetRegistry toolsets;
    private final ProviderRouter router;
    AgentContextAssembler(PromptBuilder promptBuilder, MiddlewareChain chain, SessionStore sessions, ToolsetRegistry toolsets, ProviderRouter router) {
        this.promptBuilder = promptBuilder; this.chain = chain; this.sessions = sessions; this.toolsets = toolsets; this.router = router;
    }
    record Prepared(Set<String> allowedTools, ToolContext toolContext, AgentStepState state) {}
    Prepared prepare(AgentCtx ctx, AgentExecutionOptions options, AgentExecutionContext execution, String runId,
        AgentHistoryContext historyContext, AgentImageService agentImages) {
        ConversationThread thread = ctx.getThread();
        SubAgentBudget budget = ctx.getBudget();
        var inheritedSnapshotContext = execution.snapshotContext();
        // CRITICAL: setup steps (system-prompt seeding, before-chain, toolset resolution) MUST
        // sit inside the try/finally — a failure in any of them previously skipped chain.after,
        // sessions.save and the terminal `done` SSE frame, leaving the frontend spinning and the
        // thread state on disk stale.
        // History-integrity sweep: repair orphan tool_use / missing tool_result pairs BEFORE
        // promptBuilder/middleware/provider see the message list. Stored threads can carry
        // orphans through process crash, snapshot rollback, manual thread.json edit, or
        // pre-1.0 middleware bugs; left untouched, OpenAI/Anthropic reject the very first
        // request with HTTP 400 ("tool_calls must be followed by tool messages") and the
        // user sees a permanently broken conversation. O(N), no-op on clean histories.
        HistoryIntegrity.SweepResult sweep = HistoryIntegrity.sweep(thread);
        if (!sweep.isClean()) {
            ctx.emit(StreamEvent.of("notice", Map.of("kind", "history_repaired", "missingResultsInserted",
                sweep.missingResultsInserted(), "orphanResultsDropped", sweep.orphanResultsDropped())));
        }
        // Derive a small runtime projection from the selected archive branch before compression.
        if (historyContext != null) historyContext.refreshContinuity(thread, runId);
        else ConversationContinuity.restore(thread, thread.getMessages());
        String updatedTitle = deriveTitle(thread);
        if (updatedTitle != null) {
            // Make the derived title durable before announcing it. This is intentionally an early, lightweight
            // full-thread save: at this point a new thread contains only the triggering user turn, and
            // FtsSessionStore serialises save/delete under the same per-thread lock.
            try {
                sessions.save(thread);
            } catch (RuntimeException saveFailure) {
                // The terminal save remains authoritative and may still succeed; title latency must not abort the
                // model run merely because this eager persistence optimisation failed.
                log.warn("early title save failed for thread {}: {}", thread.getId(), saveFailure.toString());
            }
            ctx.emit(StreamEvent.of("title_updated",
                Map.of("threadId", thread.getId(), "title", updatedTitle,
                    "fullTitle", thread.getFullTitle() == null ? updatedTitle : thread.getFullTitle())));
        }
        // Detect /skill explicit invocation: the SlashCommandService expands the skill body
        // into the user message wrapped as `<skill name="...">`. When present, skip the
        // skills summary and plan-mode nudge in the system prompt to save tokens.
        boolean skillDirective = isSkillDirective(thread);
        promptBuilder.ensureSystem(thread, skillDirective);
        if (skillDirective) ctx.getActiveSkills().observeDirective(thread.getMessages());
        chain.before(ctx);

        Set<String> allowedTools = toolsets.resolve(thread.getToolsets());

        // Remove update_goal when not in goal mode — prevents the model from
        // seeing an irrelevant tool definition and wasting a tool call.
        if (!GoalPromptContext.active(thread.getMessages())) {
            allowedTools.remove("update_goal");
        }

        // Sub-agents cannot interact with the user — remove ask_user to prevent
        // the model from attempting user interaction that would deadlock or be ignored.
        if (thread.getSubagentDepth() > 0) {
            allowedTools.remove("ask_user");
        }

        ToolContext toolCtx = new ToolContext(thread, null, ctx::emit, budget);
        toolCtx.setAgentContext(ctx);
        toolCtx.setOptions(options);
        toolCtx.setRunId(runId);
        String interactionRoot = thread.getInteractionRootThreadId();
        toolCtx.setRootThreadId(interactionRoot != null && !interactionRoot.isBlank() ? interactionRoot
            : inheritedSnapshotContext == null ? thread.getId() : inheritedSnapshotContext.rootThreadId);
        toolCtx.setAgentId(thread.getSubagentDepth() == 0 ? "root" : "subagent_" + thread.getId());
        toolCtx.setSubagentThreadId(thread.getSubagentDepth() == 0 ? null : thread.getId());

        // The thread stores the user's preference. These run-local values store the endpoint/model that actually
        // served this top-level run. Once fallback takes over, later tool iterations stay there; recovery probing
        // belongs to the next user run and cannot change model behaviour halfway through one task.
        AgentStepState state = new AgentStepState(thread, options);
        AtomicReference<String> runProvider = state.runProvider;
        AtomicReference<String> runModel = state.runModel;
        ctx.setLastProvider(runProvider.get() != null
            ? runProvider.get() : router.defaultProviderName().orElse(null));
        ctx.setLastModel(runModel.get());
        ctx.setContextRequestProjection(() -> {
            List<ChatMessage> projected = ConversationContinuity.previewRequestMessages(ctx, ctx.getIteration());
            if (agentImages != null) projected = agentImages.withImageReferences(projected);
            List<Map<String, Object>> definitions = ctx.getRequestToolDefinitions();
            if (agentImages != null && !definitions.isEmpty()) {
                definitions = agentImages.inspectionToolsForTarget(definitions, ctx.getLastProvider(), ctx.getLastModel());
            }
            return ModelProvider.ChatRequest.builder().messages(projected).tools(definitions).build();
        });

        return new Prepared(allowedTools, toolCtx, state);
    }
    /**
     * Detect whether the current turn is an explicit {@code /skill} invocation. Delegates to
     * {@link SkillDirectiveHelper} which checks the ThreadState marker first, then falls back to
     * content-based detection for backward compatibility.
     */
    private static boolean isSkillDirective(ConversationThread thread) {
        return SkillDirectiveHelper.isSkillDirective(thread);
    }
    /** Derive the title from the exact human input before compression or directive expansion can obscure it. */
    private String deriveTitle(ConversationThread thread) {
        if (thread.getSubagentDepth() != 0) {
            return null;
        }
        List<ChatMessage> msgs = thread.getMessages();
        ChatMessage trigger = null;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            ChatMessage m = msgs.get(i);
            if ("user".equals(m.getRole())
                && !TitleMiddleware.isInternalUserMessage(m.getContent())) {
                trigger = m;
                break;
            }
        }
        if (trigger == null || trigger.getContent() == null || trigger.getContent().isBlank()) {
            return null;
        }
        // Prefer the originalInput (user's raw slash-command, e.g. "/skill code-debug ...") for
        // title generation; fall back to the expanded content otherwise.
        String content = trigger.getOriginalInput() != null
            ? trigger.getOriginalInput() : trigger.getContent();
        String updatedTitle = null;
        if (thread.getTitle() == null || thread.getTitle().isBlank() || "新会话".equals(thread.getTitle())) {
            String fullTitle = TitleMiddleware.fullTitleFor(content);
            String title = TitleMiddleware.titleFor(content);
            if (!title.isBlank()) {
                thread.setTitle(title);
                thread.setFullTitle(fullTitle);
                updatedTitle = title;
            }
        }
        return updatedTitle;
    }
}
