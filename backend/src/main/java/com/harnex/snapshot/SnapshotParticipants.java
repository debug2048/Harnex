package com.harnex.snapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import com.harnex.model.ConversationThread;
import com.harnex.snapshot.SnapshotModels.*;
/** Stable participant order; a duplicate owner must fail at startup rather than overwrite another domain's state. */
final class SnapshotParticipants {
    private final List<SnapshotParticipant> participants;
    SnapshotParticipants(List<SnapshotParticipant> participants) {
        if (participants == null || participants.isEmpty()) throw new IllegalArgumentException("Snapshot participants are required");
        Set<String> ids = new HashSet<>();
        for (var participant : participants) {
            if (participant.id() == null || participant.id().isBlank() || !ids.add(participant.id())) {
                throw new IllegalArgumentException("Duplicate or missing snapshot participant id");
            }
        }
        this.participants = participants.stream().sorted(Comparator.comparing(SnapshotParticipant::phase).thenComparing(SnapshotParticipant::id)).toList();
    }
    void capture(Path directory, ConversationThread thread, SnapshotStore storage, ConversationPayload manifest) throws IOException {
        for (var participant : participants) participant.capture(directory, thread, storage, manifest);
    }
    List<SnapshotParticipant.Restoration> prepare(Path directory, ConversationPayload manifest, SnapshotStore storage,
        SnapshotParticipant.Phase phase) throws IOException {
        var prepared = new ArrayList<SnapshotParticipant.Restoration>();
        for (var participant : participants) if (phase == null || participant.phase() == phase) {
            prepared.add(participant.prepare(directory, manifest, storage));
        }
        return List.copyOf(prepared);
    }
    void enrich(Path directory, List<Snapshot> snapshots, SnapshotStore storage) {
        for (var participant : participants) participant.enrich(directory, snapshots, storage);
    }
    static void restore(List<SnapshotParticipant.Restoration> prepared, ConversationThread target) throws IOException {
        for (var restoration : prepared) restoration.restore(target);
    }
}
