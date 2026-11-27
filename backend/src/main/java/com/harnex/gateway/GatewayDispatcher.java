package com.harnex.gateway;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.harnex.application.run.GatewayRunService;
import com.harnex.application.run.RunRequestService;
import com.harnex.config.AgentConfig;
import com.harnex.config.ProjectRuntime;
import com.harnex.core.AgentExecutionOptions;
import com.harnex.execution.TextTarget;
import com.harnex.model.StreamEvent;
import com.harnex.run.RunHandle;
import com.harnex.run.RunEventBus;
import com.harnex.util.JsonFingerprint;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/** Channel authorization, sticky conversation bindings and delivery; all execution uses the application Run service. */
@Slf4j @Service @ProjectRuntime
public class GatewayDispatcher {
    private final GatewayRunService requests;
    private final AgentConfig cfg;
    private static final ObjectMapper BIND_M = new ObjectMapper();
    private final Map<String, String> threadBinding = new ConcurrentHashMap<>();
    private Path bindingsFile;
    private final Map<String, Semaphore> userPermits = new ConcurrentHashMap<>();
    private final Map<String, IdempotentEntry> recentReplies = new ConcurrentHashMap<>();
    private final Map<String, PendingReply> activeReplies = new ConcurrentHashMap<>();
    private final Set<String> allowDenyLogged = ConcurrentHashMap.newKeySet();
    private static final long IDEMPOTENCY_TTL_MS = 2L * 60_000L;
    private static final long IDEMPOTENCY_TEXT_FALLBACK_TTL_MS = 10_000L;
    private static final long ASYNC_DISPATCH_TIMEOUT_MS = 5 * 60_000L;
    private static final int IDEMPOTENCY_MAX_ENTRIES = 1024;
    private record IdempotentEntry(String reply, String threadId, String textHash, long expiresAt) {}
    private final ScheduledThreadPoolExecutor timeouts = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "gateway-timeouts"); thread.setDaemon(true); return thread;
    });

    public GatewayDispatcher(GatewayRunService requests, AgentConfig cfg) {
        this.requests = requests; this.cfg = cfg;
        timeouts.setRemoveOnCancelPolicy(true);
    }



    public static final String BUSY_REPLY = "\u23f3 \u670d\u52a1\u7e41\u5fd9\uff0c\u8bf7\u7a0d\u5019\u91cd\u8bd5\u3002";

    public static final String UNAUTHORIZED_SENDER_REPLY =
        "\u26d4 \u672a\u6388\u6743\u7684\u53d1\u9001\u8005\uff0c\u8bf7\u8054\u7cfb\u7ba1\u7406\u5458\u52a0\u767d\u540d\u5355\u3002";

    public static final String PREVIOUS_RUN_ACTIVE_REPLY =
        "\u23f3 \u4e0a\u4e00\u8f6e\u4ecd\u5728\u5904\u7406\u4e2d\uff0c\u8bf7\u7a0d\u5019\u518d\u53d1\u3002";

    public static final String THREAD_BUSY_REPLY =
        "\u23f3 \u8be5\u4f1a\u8bdd\u4ecd\u5728\u5904\u7406\u4e2d\uff0c\u8bf7\u7a0d\u5019\u518d\u53d1\u3002";

    private static String buildIdemKey(String bindKey, String messageId, String text) {
        if (messageId != null && !messageId.isBlank()) {
            return bindKey + "#msg:" + messageId;
        }
        return bindKey + "#text:" + contentHash(text);
    }

    private static long idemTtlFor(String messageId) {
        return (messageId != null && !messageId.isBlank()) ? IDEMPOTENCY_TTL_MS : IDEMPOTENCY_TEXT_FALLBACK_TTL_MS;
    }

    private static String contentHash(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private void sweepIdempotencyCache() {
        long now = System.currentTimeMillis();
        // Soft sweep first: drop expired entries. Use >= so the subsequent put doesn't
        // transiently exceed the cap (sweep is called before put).
        if (recentReplies.size() >= IDEMPOTENCY_MAX_ENTRIES) {
            recentReplies.entrySet().removeIf(e -> e.getValue().expiresAt < now);
        }
        // Hard cap: if a sustained burst of legitimate-but-distinct messages keeps every
        // entry inside its TTL window, the soft sweep above reclaims nothing and the cache
        // would grow unbounded. Force-evict the entries closest to expiry until back under
        // a 90% high-water mark. This bounds heap usage in a worst-case IM-flood scenario
        // (the only cost of force-eviction is losing idempotency on the dropped entries
        // \u2014 a re-delivery of one of those would re-run the agent rather than serving from
        // cache, which is correctness-preserving but wastes one extra LLM call).
        if (recentReplies.size() >= IDEMPOTENCY_MAX_ENTRIES) {
            int target = IDEMPOTENCY_MAX_ENTRIES * 9 / 10;
            recentReplies.entrySet().stream().sorted(Comparator.comparingLong(e -> e.getValue().expiresAt))
                .limit(Math.max(0, recentReplies.size() - target)).map(Map.Entry::getKey).toList()
                .forEach(recentReplies::remove);
        }
    }

    private boolean senderAllowed(String channel, String user) {
        List<String> allow = cfg == null || cfg.getGateway() == null ? null : cfg.getGateway().getAllowedSenders();
        if (allow == null || allow.isEmpty()) {
            // Fail-closed. Log once per (channel,user) pair so the operator can see who is
            // being rejected and add them — without flooding the log on a chatty group.
            if (allowDenyLogged.add((channel == null ? "" : channel) + "|" + (user == null ? "" : user))) {
                log.warn("Gateway sender denied (channel={}, user={}): allowed-senders is empty. "
                    + "Set harnex.gateway.allowed-senders to [\"*\"] to allow all, or list specific "
                    + "ids / channel:id pairs.", channel, user);
            }
            return false;
        }
        if (allow.size() == 1 && "*".equals(allow.get(0).trim()))
            return true;
        String c = channel == null ? "" : channel.trim().toLowerCase(Locale.ROOT);
        String u = user == null ? "" : user.trim();
        if (u.isEmpty())
            return false;
        String uLower = u.toLowerCase(Locale.ROOT);
        for (String entry : allow) {
            if (entry == null)
                continue;
            String e = entry.trim();
            if (e.isEmpty() || e.startsWith("#"))
                continue;
            if ("*".equals(e))
                return true;
            int colon = e.indexOf(':');
            if (colon < 0) {
                if (e.equalsIgnoreCase(u))
                    return true;
            } else {
                String ec = e.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String eu = e.substring(colon + 1).trim();
                if (ec.equals(c) && eu.equalsIgnoreCase(uLower))
                    return true;
            }
        }
        return false;
    }

    @PostConstruct
    void loadBindings() {
        try {
            String dataDir = (cfg == null ? new AgentConfig() : cfg).getDataDir();
            this.bindingsFile = Paths.get(dataDir, "automation/gateway-bindings.json");
            if (Files.isRegularFile(bindingsFile)) {
                Map<String, String> persisted = BIND_M.readValue(Files.readString(bindingsFile, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() {});
                if (persisted != null) {
                    threadBinding.putAll(persisted);
                    log.info("GatewayDispatcher loaded {} persisted bindings from {}", persisted.size(), bindingsFile);
                }
            }
        } catch (Exception e) {
            log.warn("GatewayDispatcher failed to load bindings ({}): {}", bindingsFile, e.getMessage());
        }
        // Subscribe to thread deletion so a WebUI delete also cleans up the IM binding.
        // Without this, threadBinding kept the deleted threadId on disk and the next IM message
        // from the same external user resolved back to it — FtsSessionStore.save then refused
        // the resurrection (see tombstone gate), so the agent silently produced replies that
        // never showed up in the sidebar / history until the 1h tombstone TTL expired. Cleaning
        // the binding triggers resolveThreadId to mint a fresh thread id on the next message,
        // which is the right user-facing behaviour ("the chat is gone — start a new one").
        try {
            requests.onConversationDeleted(deletedId -> {
                if (deletedId == null || deletedId.isEmpty())
                    return;
                List<String> victims = new ArrayList<>();
                for (var e : threadBinding.entrySet()) {
                    if (deletedId.equals(e.getValue()))
                        victims.add(e.getKey());
                }
                if (victims.isEmpty())
                    return;
                for (String k : victims) {
                    threadBinding.remove(k, deletedId);
                }
                log.info("GatewayDispatcher purged {} IM binding(s) for deleted thread {}", victims.size(), deletedId);
                persistBindings();
            });
        } catch (Exception e) {
            log.warn("GatewayDispatcher failed to register thread-delete listener: {}", e.getMessage());
        }
    }

    private synchronized void persistBindings() {
        if (bindingsFile == null) {
            return;
        }
        // Snapshot under the monitor so the JSON we serialise is internally consistent.
        Map<String, String> snapshot = new HashMap<>(threadBinding);
        try {
            Files.createDirectories(bindingsFile.getParent());
            // Unique tmp suffix per write — prevents a stale leftover .tmp from a prior crashed
            // write from being mistaken as ours and silently overwritten mid-move on platforms
            // where ATOMIC_MOVE falls through. Also prevents two unsynchronised callers (e.g.
            // an alternative future caller path) from clobbering the same tmp.
            Path tmp = bindingsFile.resolveSibling(
                bindingsFile.getFileName() + "." + Long.toUnsignedString(System.nanoTime(), 36) + ".tmp");
            try {
                Files.writeString(tmp, BIND_M.writeValueAsString(snapshot), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, bindingsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException atomicFail) {
                    Files.move(tmp, bindingsFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                // Best-effort cleanup: if the move succeeded the source is already gone, so this
                // is a no-op; if the write/move threw we don't want a half-written .tmp leaking.
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    /* best effort */ }
            }
        } catch (IOException e) {
            log.warn("GatewayDispatcher persist bindings failed: {}", e.getMessage());
        }
    }

    private String resolveThreadId(String bindKey) {
        String existing = threadBinding.get(bindKey);
        if (existing != null) {
            return existing;
        }
        String created = UUID.randomUUID().toString();
        String prior = threadBinding.putIfAbsent(bindKey, created);
        if (prior != null) {
            return prior;
        }
        persistBindings();
        return created;
    }

    public DispatchResult dispatch(String channel, String user, String threadKey, String text, int replyCap) {
        return dispatch(channel, user, threadKey, null, text, replyCap);
    }

    public DispatchResult dispatch(String channel, String user, String threadKey, String messageId, String text, int replyCap) {
        DispatchTask task = start(channel, user, threadKey, messageId, text, replyCap, null, null, null, null, false, null, null, 0);
        try { return task.completion().get(); }
        catch (InterruptedException interrupted) {
            if (task.runId() != null) requests.cancel(task.runId());
            Thread.currentThread().interrupt();
            return new DispatchResult(task.initial().threadId(), "[agent cancelled]", 0);
        } catch (ExecutionException failure) {
            return new DispatchResult(task.initial().threadId(), "[agent error] " + failure.getCause().getMessage(), 0);
        }
    }

    public DispatchResult asyncDispatch(String channel, String user, String threadKey, String text, int replyCap, ReplyCallback callback) {
        return asyncDispatch(channel, user, threadKey, null, text, replyCap, callback);
    }

    public DispatchResult asyncDispatch(String channel, String user, String threadKey, String messageId, String text,
        int replyCap, ReplyCallback callback) {
        return start(channel, user, threadKey, messageId, text, replyCap, callback, null, null, null, false, null, null,
            ASYNC_DISPATCH_TIMEOUT_MS).initial();
    }

    public DispatchResult asyncDispatch(String channel, String user, String threadKey, String text, ReplyCallback callback) {
        return asyncDispatch(channel, user, threadKey, text, 0, callback);
    }

    public DispatchResult dispatchAuthenticated(String channel, String user, String threadKey, String messageId, String text,
        int replyCap, ReplyCallback callback, AgentExecutionOptions options, BiConsumer<String, String> onStarted,
        Consumer<StreamEvent> onEvent, TextTarget target, String permissionMode) {
        Objects.requireNonNull(onStarted, "authenticated transport must track the admitted Run");
        Objects.requireNonNull(onEvent, "authenticated transport must consume Run events");
        return start(channel, user, threadKey, messageId, text, replyCap, callback, options, onStarted, onEvent, true,
            target, permissionMode, 30L * 60_000).initial();
    }

    private DispatchTask start(String channel, String user, String threadKey, String messageId, String text,
        int replyCap, ReplyCallback callback, AgentExecutionOptions options, BiConsumer<String, String> onStarted,
        Consumer<StreamEvent> onEvent, boolean senderAdmitted, TextTarget target, String permissionMode, long timeoutMs) {
        if (text == null || text.isBlank()) return finished(new DispatchResult(null, "", 0), callback);
        if (!senderAdmitted && !senderAllowed(channel, user)) return finished(new DispatchResult(null, UNAUTHORIZED_SENDER_REPLY, 0), callback);
        String binding = channel + "|" + (user == null ? "anon" : user) + "|" + (threadKey == null ? "" : threadKey);
        String cacheKey = buildIdemKey(binding, messageId, text), textHash = contentHash(text);
        IdempotentEntry cached = recentReplies.get(cacheKey);
        if (cached != null && cached.expiresAt > System.currentTimeMillis() && cached.textHash.equals(textHash)) {
            return finished(new DispatchResult(cached.threadId, cached.reply, 0), callback);
        }
        sweepIdempotencyCache();
        String threadId = resolveThreadId(binding);
        Semaphore permit = userPermits.computeIfAbsent(binding, ignored -> new Semaphore(1));
        if (!permit.tryAcquire()) return finished(new DispatchResult(threadId, PREVIOUS_RUN_ACTIVE_REPLY, 0), callback);
        // Stable upstream IDs use the persistent Run receipt. Text-only callers retain the short local
        // redelivery window, but a deliberate later repetition receives a new request identity.
        String requestId = "gateway_" + (messageId == null || messageId.isBlank() ? UUID.randomUUID().toString().replace("-", "")
            : JsonFingerprint.sha256(Map.of("binding", binding, "messageId", messageId)));
        RunRequestService.CreateResult admitted;
        try {
            admitted = requests.submit(new GatewayRunService.Command(threadId, binding, channel, user, requestId, text, options, target, permissionMode),
                onStarted == null ? null : run -> onStarted.accept(run.getThreadId(), run.getRunId()));
            if (Set.of("conversation_deleted", "thread_deleted", "thread_deleted_persisted").contains(Objects.toString(admitted.rejectCode(), ""))) {
                threadBinding.remove(binding, threadId);
                threadId = resolveThreadId(binding);
                admitted = requests.submit(new GatewayRunService.Command(threadId, binding, channel, user, requestId, text, options, target, permissionMode),
                onStarted == null ? null : run -> onStarted.accept(run.getThreadId(), run.getRunId()));
            }
        } catch (RuntimeException failure) {
            permit.release();
            return finished(new DispatchResult(threadId, "[agent error] " + failure.getMessage(), 0), callback);
        }
        if (admitted.rejectCode() != null) {
            permit.release();
            String reply = switch (admitted.rejectCode()) {
                case "thread_busy", "conversation_busy", "predecessor_incomplete" -> THREAD_BUSY_REPLY;
                case "runtime_draining", "executor_saturated" -> BUSY_REPLY;
                default -> "[agent error] " + admitted.rejectMessage();
            };
            return finished(new DispatchResult(threadId, reply, 0), callback);
        }
        RunHandle run = admitted.run();
        PendingReply pending = new PendingReply(run, permit, cacheKey, textHash, messageId, replyCap, callback);
        activeReplies.put(run.getRunId(), pending);
        var initial = new DispatchResult(run.getThreadId(), "⏳ Processing...", 0);
        try {
            pending.watch(onEvent, timeoutMs);
        } catch (RuntimeException failure) {
            requests.cancel(run.getRunId());
            pending.deliver("[agent error] " + failure.getMessage());
            // Admission is already durable. Keep the channel reservation until shared execution exits.
            try { pending.watch(null, timeoutMs); }
            catch (RuntimeException unavailable) { pending.complete(); }
        }
        return new DispatchTask(initial, run.getRunId(), pending.completion);
    }

    private DispatchTask finished(DispatchResult result, ReplyCallback callback) {
        deliverReply(callback, result);
        return new DispatchTask(result, null, CompletableFuture.completedFuture(result));
    }

    private static void deliverReply(ReplyCallback callback, DispatchResult result) {
        if (callback == null) return;
        try { callback.onComplete(result.threadId(), result.reply(), result.durationMs()); }
        catch (RuntimeException failure) { log.warn("Gateway reply delivery failed: {}", failure.toString()); }
    }

    private final class PendingReply {
        final RunHandle run;
        final Semaphore permit;
        final String cacheKey, textHash, messageId;
        final int replyCap;
        final ReplyCallback callback;
        final long startedAt = System.currentTimeMillis();
        final CompletableFuture<DispatchResult> completion = new CompletableFuture<>();
        final AtomicBoolean finished = new AtomicBoolean(), delivered = new AtomicBoolean();
        volatile RunEventBus.Subscription subscription;
        volatile ScheduledFuture<?> timeout;

        PendingReply(RunHandle run, Semaphore permit, String cacheKey, String textHash, String messageId, int replyCap, ReplyCallback callback) {
            this.run = run; this.permit = permit; this.cacheKey = cacheKey; this.textHash = textHash;
            this.messageId = messageId; this.replyCap = replyCap; this.callback = callback;
        }

        void watch(Consumer<StreamEvent> events, long timeoutMs) {
            if (finished.get()) return;
            if (timeoutMs > 0 && timeout == null) timeout = timeouts.schedule(() -> {
                if (finished.get()) return;
                requests.cancel(run.getRunId());
                deliver("[agent timeout]");
                // Cancellation is cooperative; the shared worker's completion owns permit release.
            }, timeoutMs, TimeUnit.MILLISECONDS);
            RunEventBus.Subscription observed = requests.observe(run, event -> {
                if (events == null) return;
                try { events.accept(event); }
                catch (RuntimeException failure) { log.debug("Gateway event delivery failed: {}", failure.toString()); }
            }, this::complete);
            subscription = observed;
            if (finished.get()) observed.close();
        }

        void complete() {
            if (!finished.compareAndSet(false, true)) return;
            String reply;
            try { reply = "executor_saturated".equals(run.getErrorCode()) ? BUSY_REPLY : requests.reply(run); }
            catch (RuntimeException failure) { reply = "[agent error] " + failure.getMessage(); }
            reply = truncate(reply);
            recentReplies.put(cacheKey, new IdempotentEntry(reply, run.getThreadId(), textHash, System.currentTimeMillis() + idemTtlFor(messageId)));
            if (timeout != null) timeout.cancel(false);
            if (subscription != null) subscription.close();
            activeReplies.remove(run.getRunId(), this);
            permit.release();
            deliver(reply);
        }

        String truncate(String reply) { return replyCap > 0 && reply.length() > replyCap ? reply.substring(0, replyCap) + "…" : reply; }
        void deliver(String reply) {
            if (!delivered.compareAndSet(false, true)) return;
            var result = new DispatchResult(run.getThreadId(), truncate(reply), System.currentTimeMillis() - startedAt);
            completion.complete(result);
            deliverReply(callback, result);
        }
    }

    @PreDestroy public void shutdown() {
        for (var pending : activeReplies.values()) requests.cancel(pending.run.getRunId());
        timeouts.shutdownNow();
    }

    private record DispatchTask(DispatchResult initial, String runId, CompletableFuture<DispatchResult> completion) {}
    @FunctionalInterface public interface ReplyCallback { void onComplete(String threadId, String reply, long durationMs); }
    public record DispatchResult(String threadId, String reply, long durationMs) {}

}
