package com.harnex.snapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import com.harnex.model.ConversationThread;
import com.harnex.snapshot.SnapshotModels.*;
/** A domain owns its capture/restore codec; prepare must validate blobs before any primary-state write. */
public interface SnapshotParticipant {
    enum Phase { CONTEXT, RESOURCE }
    String id();
    Phase phase();
    void capture(Path directory, ConversationThread thread, SnapshotStore storage, ConversationPayload manifest) throws IOException;
    Restoration prepare(Path directory, ConversationPayload manifest, SnapshotStore storage) throws IOException;
    default void enrich(Path directory, List<Snapshot> snapshots, SnapshotStore storage) {}
    @FunctionalInterface interface Restoration { void restore(ConversationThread target) throws IOException; }
}
