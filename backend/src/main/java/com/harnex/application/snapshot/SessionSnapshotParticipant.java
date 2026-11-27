package com.harnex.application.snapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.core.type.TypeReference;
import com.harnex.config.ProjectRuntime;
import com.harnex.model.*;
import com.harnex.session.SessionStore;
import com.harnex.snapshot.*;
import com.harnex.snapshot.SnapshotModels.*;
import com.harnex.tool.ToolCallSummary;
import lombok.extern.slf4j.Slf4j;
/** Session snapshots own the existing messages/states blob codecs and legacy display reconstruction. */
@Component @ProjectRuntime @Slf4j
public final class SessionSnapshotParticipant implements SnapshotParticipant, SnapshotSessions, SnapshotToolDescriptions {
    private static final TypeReference<List<ChatMessage>> MESSAGE_LIST = new TypeReference<>() {};
    private final SessionStore sessions;
    public SessionSnapshotParticipant(SessionStore sessions) { this.sessions = sessions; }
    @Override public String id() { return "session"; }
    @Override public Phase phase() { return Phase.CONTEXT; }
    @Override public Optional<ConversationThread> get(String id) { return sessions.get(id); }
    @Override public void save(ConversationThread thread) { sessions.save(thread); }
    @Override public List<String> summaries(List<ToolCall> calls) { return ToolCallSummary.forRestorePoints(calls); }
    @Override public void capture(Path directory, ConversationThread thread, SnapshotStore storage, ConversationPayload manifest) throws IOException {
        manifest.messagesHash = storage.writeJsonBlob(directory, "conversations/messages", thread.getMessages());
        manifest.stateHash = storage.writeJsonBlob(directory, "conversations/states", thread.getState());
        manifest.model = thread.getModel(); manifest.provider = thread.getProvider(); manifest.reasoningEffort = thread.getReasoningEffort();
        manifest.toolsets = thread.getToolsets() == null ? List.of() : List.copyOf(thread.getToolsets());
    }
    @Override public Restoration prepare(Path directory, ConversationPayload manifest, SnapshotStore storage) throws IOException {
        var messages = storage.readJsonBlob(directory, "conversations/messages", manifest.messagesHash, MESSAGE_LIST);
        var state = storage.readJsonBlob(directory, "conversations/states", manifest.stateHash, ThreadState.class);
        return target -> {
            target.setMessages(new ArrayList<>(messages)); target.setHumanTurnContext(null); target.setState(state);
            target.setModel(manifest.model); target.setProvider(manifest.provider); target.setReasoningEffort(manifest.reasoningEffort);
            target.setToolsets(manifest.toolsets == null ? List.of() : new ArrayList<>(manifest.toolsets));
        };
    }
    /**
     * Older restore points persisted only the tool name (for example, {@code bash}). Recover the call description from
     * the captured conversation so existing histories are useful without rewriting their on-disk indexes.
     */
    @Override public void enrich(Path threadDir, List<Snapshot> snapshots, SnapshotStore storage) {
        for (Snapshot snapshot : snapshots) {
            if (!"pre_tool".equals(snapshot.kind) || snapshot.conversationHash == null
                || hasDetailedToolSummary(snapshot.toolSummaries)) {
                continue;
            }
            try {
                ConversationPayload payload = storage.readConversationPayload(threadDir, snapshot.conversationHash);
                List<ChatMessage> messages = storage.readJsonBlob(threadDir, "conversations/messages", payload.messagesHash,
                    MESSAGE_LIST);
                for (int i = messages.size() - 1; i >= 0; i--) {
                    List<ToolCall> calls = messages.get(i).getToolCalls();
                    if (calls == null || calls.isEmpty()) {
                        continue;
                    }
                    Set<String> legacyNames = snapshot.toolSummaries == null ? Set.of()
                        : snapshot.toolSummaries.stream().filter(Objects::nonNull)
                            .map(name -> name.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
                    List<ToolCall> matchingCalls = legacyNames.isEmpty() ? calls
                        : calls.stream().filter(call -> call != null && call.getName() != null
                            && legacyNames.contains(call.getName().toLowerCase(Locale.ROOT))).toList();
                    List<String> summaries = SnapshotStore.sanitizeSnapshotStrings(ToolCallSummary.forRestorePoints(matchingCalls));
                    if (!summaries.isEmpty()) {
                        snapshot.toolSummaries = summaries;
                    }
                    break;
                }
            } catch (Exception e) {
                log.debug("Cannot enrich legacy restore point {}: {}", snapshot.seq, e.getMessage());
            }
        }
    }
    private static boolean hasDetailedToolSummary(List<String> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return false;
        }
        return summaries.stream().filter(Objects::nonNull).anyMatch(summary -> summary.contains(": ")
            || summary.startsWith("write ") || summary.startsWith("edit "));
    }
}
