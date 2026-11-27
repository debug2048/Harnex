package com.harnex.provider;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.harnex.net.HttpExchangeState;

/** Foreground Interactions continuation: retain the original stateless input and sum final per-hop usage. */
final class GeminiContinuation {
    private static final int MAX_HOPS = 64;
    private static final int MAX_TOKEN_CHARS = 1_048_576;
    private final Map<String, Object> original;
    private final Set<String> tokens = new HashSet<>();
    private ProviderTokenUsage usage;
    private long contextPrompt;
    private int hops;
    private boolean continued;

    GeminiContinuation(Map<String, Object> original) {
        this.original = new LinkedHashMap<>(original);
    }

    void recordHop(ProviderTokenUsage reported) {
        if (hops++ == 0 && reported != null) contextPrompt = reported.prompt();
        if (reported == null) return;
        usage = usage == null ? reported : new ProviderTokenUsage(
            usage.prompt() + reported.prompt(), usage.completion() + reported.completion(),
            usage.cachedInput() + reported.cachedInput(), usage.cacheWriteInput() + reported.cacheWriteInput(),
            usage.reasoning() + reported.reasoning());
    }

    Map<String, Object> next(String token) {
        if (token == null || token.isBlank()) {
            throw new ProviderException("incomplete", "Gemini requires_continuation omitted continuation_token");
        }
        if (token.length() > MAX_TOKEN_CHARS || hops >= MAX_HOPS) {
            throw new ProviderException("agent_oversize", "Gemini continuation exceeded its bounded response limit");
        }
        if (!tokens.add(token)) {
            throw new ProviderException("incomplete", "Gemini returned a repeated continuation token");
        }
        // store:false requires the original input, not the generated prefix or previous_interaction_id.
        // The opaque token carries the continuation state. Model, tools and generation config remain identical.
        Map<String, Object> next = new LinkedHashMap<>(original);
        next.put("continuation_token", token);
        continued = true;
        return next;
    }

    ProviderTokenUsage usage() { return usage; }
    long contextPrompt() { return contextPrompt; }

    ProviderException failure(ProviderException cause) {
        if (!continued) return cause.withUsage(usage);
        // A later 429/5xx must not make the router restart an already accepted, partially generated request.
        ProviderException failure = new ProviderException(cause.code, cause.getMessage(),
            HttpExchangeState.Acceptance.ACCEPTED, cause.upstreamRequestId, cause.retryAfterMillis);
        failure.initCause(cause);
        return failure.withUsage(usage);
    }
}
