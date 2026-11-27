package com.harnex.application.snapshot;
import com.harnex.snapshot.SnapshotModels;

import org.springframework.stereotype.Service;
import com.harnex.config.ProjectRuntime;
import com.harnex.conversation.ConversationException;
import com.harnex.run.ActiveAgentRegistry;
import com.harnex.run.RunCoordinator;
import com.harnex.session.SessionStore;
import com.harnex.snapshot.SnapshotService;
import com.harnex.util.Ids;

/** All snapshot entrypoints share replay and atomic conversation reservation, outside HTTP adapters. */
@Service @ProjectRuntime
public final class SnapshotCommands {
    private final SnapshotService snapshots;
    private final SessionStore sessions;
    private final ActiveAgentRegistry active;
    private final RunCoordinator runs;
    public SnapshotCommands(SnapshotService snapshots, SessionStore sessions, ActiveAgentRegistry active, RunCoordinator runs) {
        this.snapshots = snapshots; this.sessions = sessions; this.active = active; this.runs = runs;
    }
    public Long take(String id, String label) {
        validateId(id);
        try (var reservation = reserve(id)) {
            return sessions.get(id).map(thread -> snapshots.takeManual(thread, label)).orElse(null);
        }
    }
    public record RestoreOutcome(SnapshotModels.RestoreResponse response, boolean replayed) {}
    public RestoreOutcome restore(String id, long seq, SnapshotModels.RestoreRequest request) {
        validateId(id);
        var replay = snapshots.replayRestore(id, seq, request);
        if (replay != null) return new RestoreOutcome(replay, true);
        try (var reservation = reserve(id)) { return new RestoreOutcome(snapshots.restore(id, seq, request), false); }
    }
    public String branch(String id, long seq, String title, String commandId) {
        validateId(id);
        if (!Ids.isSafeCallId(commandId)) throw new ConversationException("bad_request", "commandId is required");
        return snapshots.branch(id, seq, title, commandId);
    }
    private Reservation reserve(String id) {
        var common = runs.tryReserveConversationMutation(id);
        if (common == null) throw new Busy();
        if (!active.tryReserve(id)) { common.close(); throw new Busy(); }
        return new Reservation(id, common);
    }
    private final class Reservation implements AutoCloseable {
        private final String id;
        private final RunCoordinator.MutationLease common;
        private Reservation(String id, RunCoordinator.MutationLease common) { this.id = id; this.common = common; }
        @Override public void close() { try { active.releaseReservation(id); } finally { common.close(); } }
    }
    private static void validateId(String id) { if (!Ids.isSafe(id)) throw new ConversationException("bad_request", "invalid conversationId"); }
    public static final class Busy extends RuntimeException { public Busy() { super("thread is currently running an agent"); } }
}
