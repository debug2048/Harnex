package com.harnex.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.harnex.config.AgentConfig;
import com.harnex.image.AgentImageService;
import com.harnex.middleware.SummarizationMiddleware;
import com.harnex.model.ConversationThread;
import com.harnex.model.StreamEvent;
import com.harnex.model.ToolCall;
import com.harnex.provider.ModelProvider;
import com.harnex.provider.ProviderRouter;

import lombok.extern.slf4j.Slf4j;

/** A single model request: target preparation, streamed output and provider-native replay metadata. */
@Slf4j
final class AgentModelTurn {
    private final AgentConfig cfg;
    private final ProviderRouter router;
    private final SummarizationMiddleware summariser;
    AgentModelTurn(AgentConfig cfg, ProviderRouter router, SummarizationMiddleware summariser) {
        this.cfg = cfg; this.router = router; this.summariser = summariser;
    }
    Turn prepare(AgentCtx ctx, AgentStepState state, String runId, int iter, boolean finalizationTurn,
        Set<String> allowedTools, ModelProvider.ChatRequest projectedRequest, AgentImageService agentImages, AgentContextAdapter contextAdapter) {
        return new Turn(ctx, state, runId, iter, finalizationTurn, allowedTools, projectedRequest, agentImages, contextAdapter);
    }
    final class Turn {
        private final AgentCtx ctx;
        private final ConversationThread thread;
        private final SubAgentBudget budget;
        private final AtomicReference<String> runProvider, runModel;
        private final ModelProvider.ChatRequest req;
        private final AtomicReference<ModelProvider.ChatRequest> preparedRequest = new AtomicReference<>();
        final AtomicReference<String> assistantText = new AtomicReference<>("");
        final AtomicReference<String> assistantReasoning = new AtomicReference<>("");
        // Opaque reasoning-continuation captured from message_end (Anthropic thinking signature /
        // Responses encrypted reasoning items) so the standalone reasoning-block message can carry it
        // for verbatim next-turn replay. Null unless the provider emitted one.
        final AtomicReference<String> assistantReasoningProvider = new AtomicReference<>();
        final AtomicReference<String> assistantReasoningToken = new AtomicReference<>();
        // Complete provider-native output items for faithful stateless history replay (currently Responses).
        // This is separate from the reasoning token because it also carries messages, calls, phase and caller.
        final AtomicReference<String> assistantResponseOutputProvider = new AtomicReference<>();
        final AtomicReference<String> assistantResponseOutputItems = new AtomicReference<>();
        final AtomicReference<List<ToolCall>> toolCalls = new AtomicReference<>(List.of());
        // Track streamed-but-not-yet-finalised text so a mid-stream provider failure
        // still persists what the user already saw.
        final StringBuilder streamedSoFar = new StringBuilder();
        final StringBuilder reasoningSoFar = new StringBuilder();
        // Mutable flag because it is captured by the provider-stream lambda; tracks whether
        // a thinking_start boundary has already been emitted for the current assistant message.
        final AtomicBoolean reasoningBlockOpen = new AtomicBoolean(false);
        // Latched when the provider emits message_end with {interrupted:true} — see
        // OpenAiCompatibleProvider.flushAccumulators. Providers signal "I tore the stream
        // down but here's the validated partial payload" so AgentLoop's catch block can
        // PREFER the provider's accumulated content + toolCalls over the local text
        // accumulator (which carries text only). Without this flag the catch block falls
        // back to {@code streamedSoFar + "[stream interrupted]"}, silently dropping the
        // toolCalls the provider already validated and which the SSE consumer ALREADY
        // observed in the message_end frame — producing a server-side history that
        // diverges from what the user saw on screen.
        final AtomicReference<Boolean> interrupted = new AtomicReference<>(Boolean.FALSE);
        // Seed audit attribution from the run's selected/default provider. A real fallback transition below
        // replaces it; successful first-attempt streams need no switch event.

        Turn(AgentCtx ctx, AgentStepState state, String runId, int iter, boolean finalizationTurn,
            Set<String> allowedTools, ModelProvider.ChatRequest projectedRequest, AgentImageService agentImages, AgentContextAdapter contextAdapter) {
            this.ctx = ctx; this.thread = ctx.getThread(); this.budget = ctx.getBudget();
            this.runProvider = state.runProvider; this.runModel = state.runModel;
            List<Map<String, Object>> toolApiDefs = ctx.getRequestToolDefinitions();
            this.req = ModelProvider.ChatRequest.builder().model(runModel.get())
                .provider(runProvider.get())
                .reasoningEffort(thread.getReasoningEffort())
                .messages(projectedRequest.getMessages())
                .targetPreparation((provider,model,call) -> {
                    // Overflow recovery must compact for the actual target, including a smaller fallback model.
                    ctx.setLastProvider(provider);
                    ctx.setLastModel(model);
                    if (agentImages != null && !toolApiDefs.isEmpty()) call.setTools(agentImages.inspectionToolsForTarget(toolApiDefs, provider, model));
                    preparedRequest.set(call);
                    if (contextAdapter != null) contextAdapter.record(runId,provider,model,call);
                })
                .tools(projectedRequest.getTools().isEmpty() ? null : projectedRequest.getTools())
                .webSearchAllowed(!finalizationTurn && allowedTools.contains("web_search"))
                // Kimi/xAI recommend a stable session/conversation id for sticky cache routing. Providers hash
                // this scope before sending it, so the upstream never receives the raw Harnex thread id.
                .promptCacheScope(thread.getId())
                // Stable per-LLM-call key: same (thread, iteration, msg-count) tuple ALWAYS
                // identifies the same logical call, so an in-flight POST whose response was
                // lost (network drop / proxy timeout) and gets re-issued by the failover
                // layer is recognised by upstream providers as a retry instead of a fresh
                // generation — preventing duplicate billing and duplicate tool execution.
                .idempotencyKey(thread.getId() == null ? null
                    : thread.getId() + "-i" + iter + "-m" + thread.getMessages().size())
                .build();
            ctx.setLastProvider(runProvider.get() != null
                ? runProvider.get() : router.defaultProviderName().orElse(null));

        }
        ModelProvider.ChatRequest request() { return req; }
        void stream() {
            if (!ctx.isCancelled()) ConversationContinuity.commitPreparedRequest(ctx, req.getMessages());
            router.streamChat(req, ev -> {
                switch (ev.getType()) {
                    case "text_delta" -> {
                        Object t = ev.getData().get("text");
                        if (t != null) {
                            streamedSoFar.append(t);
                        }
                        ctx.emit(ev);
                    }
                    case "message_start" -> {
                        // Capture the provider/model that actually accepted this stream so audit attribution
                        // stays correct even when no provider_switched event occurs.
                        Object provider = ev.getData().get("provider");
                        if (provider instanceof String s && !s.isBlank()) {
                            ctx.setLastProvider(s);
                            runProvider.set(s);
                        }
                        Object model = ev.getData().get("model");
                        if (model instanceof String s && !s.isBlank()) {
                            runModel.set(s);
                            ctx.setLastModel(s);
                        }
                        ctx.emit(ev);
                    }
                    case "provider_switched" -> {
                        // Capture the post-fallback target so auditLog.recordAssistant attributes the message
                        // to the endpoint that actually served it.
                        Object to = ev.getData().get("to");
                        if (to instanceof String s && !s.isBlank()) {
                            ctx.setLastProvider(s);
                            runProvider.set(s);
                        }
                        Object actualModel = ev.getData().get("actualModel");
                        if (actualModel instanceof String s && !s.isBlank()) {
                            runModel.set(s);
                            ctx.setLastModel(s);
                        }
                        // Reset per-iteration accumulators. The router only fails over when
                        // no user-visible text/thinking has been emitted (see
                        // {@link ProviderRouter.guardedEmit}), but the failed provider may
                        // still have emitted a message_end carrying validated toolCalls or
                        // an `interrupted=true` flag (think: provider produced tool_calls
                        // then died before any text_delta). If we leave those values
                        // latched, a subsequent non-transient failure on the NEW provider
                        // would persist an assistant message that mixes:
                        // - the previous provider's tool_calls
                        // - the new provider's stream-interrupted marker
                        // and on the NEXT iteration the model would see orphan
                        // assistant.tool_calls with no matching tool result \u2014 which
                        // OpenAI/Anthropic reject outright ("tool_calls must be followed
                        // by tool messages"). Clear everything so the new provider starts
                        // from a clean slate, matching the semantics the user saw.
                        assistantText.set("");
                        assistantReasoning.set("");
                        // Clear reasoning-continuation metadata too, else a failed provider's
                        // token/provider tag leaks onto the NEXT provider's reasoning block
                        // (e.g. openai-responses token mis-tagged onto an openai-compatible turn).
                        assistantReasoningProvider.set(null);
                        assistantReasoningToken.set(null);
                        assistantResponseOutputProvider.set(null);
                        assistantResponseOutputItems.set(null);
                        toolCalls.set(List.of());
                        interrupted.set(Boolean.FALSE);
                        streamedSoFar.setLength(0);
                        reasoningSoFar.setLength(0);
                        reasoningBlockOpen.set(false);
                        ctx.emit(ev);
                    }
                    case "thinking_delta" -> {
                        Object t = ev.getData().get("text");
                        if (t != null) {
                            reasoningSoFar.append(t);
                            if (!reasoningBlockOpen.getAndSet(true)) {
                                ctx.emit(StreamEvent.of("thinking_start", Map.of()));
                            }
                        }
                        ctx.emit(ev);
                    }
                    case "message_end" -> {
                        Object intr = ev.getData().get("interrupted");
                        boolean eventInterrupted = intr instanceof Boolean b && b;
                        if (eventInterrupted) {
                            interrupted.set(Boolean.TRUE);
                        }
                        String finalContent = String.valueOf(ev.getData().getOrDefault("content", ""));
                        // An interrupted terminal payload is not newly authorised visible output. Retain only
                        // content already delivered through text_delta; otherwise a strict-terminal provider
                        // could leak a draft while Router still considers the attempt safe to fail over.
                        assistantText.set(eventInterrupted ? streamedSoFar.toString() : finalContent);

                        // Process reasoning first to determine if we need to emit it
                        Object reasoning = ev.getData().get("reasoning");
                        String reasoningStr = null;
                        if (!eventInterrupted && reasoning instanceof String s && !s.isBlank()) {
                            assistantReasoning.set(s);
                            reasoningStr = s;
                        } else if (reasoningSoFar.length() > 0) {
                            assistantReasoning.set(reasoningSoFar.toString());
                            reasoningStr = reasoningSoFar.toString();
                        }

                        // Opaque reasoning-continuation token (Anthropic signature / Responses encrypted
                        // reasoning items). Persisted on the reasoning block below for next-turn replay.
                        if (!eventInterrupted) {
                            Object rProv = ev.getData().get("reasoningProvider");
                            if (rProv instanceof String rp && !rp.isBlank()) {
                                assistantReasoningProvider.set(rp);
                            }
                            Object rTok = ev.getData().get("reasoningToken");
                            if (rTok instanceof String rt && !rt.isBlank()) {
                                assistantReasoningToken.set(rt);
                            }
                            Object outputProvider = ev.getData().get("responseOutputProvider");
                            if (outputProvider instanceof String op && !op.isBlank()) {
                                assistantResponseOutputProvider.set(op);
                            }
                            Object outputItems = ev.getData().get("responseOutputItems");
                            if (outputItems instanceof String oi && !oi.isBlank()) {
                                assistantResponseOutputItems.set(oi);
                            }
                        }

                        // Close the active reasoning block so the UI can render it as a standalone node.
                        if (reasoningStr != null && !reasoningStr.isEmpty()) {
                            ctx.emit(StreamEvent.of("thinking_end", Map.of("text", reasoningStr)));
                            reasoningBlockOpen.set(false);
                        }

                        // Defensive: ensure frontend always receives a signal when there's visible content
                        // or a tool-only assistant turn. Reasoning-only turns are already surfaced via
                        // thinking_end above, so don't synthesize a text_delta for them.
                        if (!eventInterrupted && streamedSoFar.length() == 0) {
                            if (!finalContent.isEmpty()) {
                                // Normal case: model produced text content
                                ctx.emit(StreamEvent.of("text_delta", Map.of("text", finalContent)));
                                streamedSoFar.append(finalContent);
                            } else {
                                // Neither content nor reasoning, but check if there are toolCalls
                                Object tc = ev.getData().get("toolCalls");
                                if (tc instanceof List<?> l && !l.isEmpty()) {
                                    // Tool-only turn: emit empty text_delta as a signal that the
                                    // assistant DID respond (by calling tools), even if no text.
                                    // This prevents the "ends on tool message" condition that
                                    // would otherwise trigger unnecessary defensive loadThread.
                                    ctx.emit(StreamEvent.of("text_delta", Map.of("text", "")));
                                    streamedSoFar.append("");
                                }
                            }
                        }

                        Object tc = ev.getData().get("toolCalls");
                        if (tc instanceof List<?> l) {
                            @SuppressWarnings("unchecked")
                            List<ToolCall> cs = (List<ToolCall>)l;
                            toolCalls.set(cs);
                        }
                        // Provider tore down the stream on error but still flushed a
                        // best-effort message_end (see OpenAiCompatibleProvider). Latch
                        // the flag so the catch block knows to honour this payload
                        // instead of falling back to streamedSoFar+[interrupted].
                    }
                    case "usage" -> {
                        // Accumulate provider-reported token usage into the SHARED budget so a
                        // delegating root agent observes the cost of every descendant
                        // sub-agent. We prefer total_tokens; fall back to prompt+completion when
                        // the provider only emits the split fields. Best-effort — a missing /
                        // malformed usage event must never break the stream.
                        long total = toLong(ev.getData().get("total"));
                        if (total <= 0) {
                            total = toLong(ev.getData().get("prompt")) + toLong(ev.getData().get("completion"));
                        }
                        if (total > 0) {
                            budget.addTokens(total);
                        }
                        // Continuation hops bill repeated prefixes. Calibrate this request against its original
                        // input, while the shared token budget above still includes every billed hop.
                        long prompt = toLong(ev.getData().getOrDefault("contextPrompt", ev.getData().get("prompt")));
                        if (summariser != null && prompt > 0) {
                            summariser.recordObservedPromptTokens(ctx, prompt,
                                preparedRequest.get() == null ? req : preparedRequest.get());
                        }
                        ctx.emit(ev);
                    }
                    default -> ctx.emit(ev);
                }
            });
            if (cfg.getSummarizer().isEnabled() && cfg.getSummarizer().isPrefixReuse()) {
                try {
                    ctx.setLastTaskRequest(com.harnex.provider.SummaryPrefix.snapshot(
                        preparedRequest.get() == null ? req : preparedRequest.get(), ctx.getLastProvider(), ctx.getLastModel()));
                } catch (RuntimeException unavailable) {
                    ctx.setLastTaskRequest(null);
                    log.debug("Summary prefix snapshot unavailable; bounded summary remains available", unavailable);
                }
            }

        }
    }
    /** Defensive coerce-to-long for {@code usage} event fields whose JSON type varies by provider. */
    private static long toLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
