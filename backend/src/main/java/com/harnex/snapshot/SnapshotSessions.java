package com.harnex.snapshot;
import java.util.Optional;
import com.harnex.model.ConversationThread;
/** Working-context access supplied by the owning session domain. */
public interface SnapshotSessions {
    Optional<ConversationThread> get(String id);
    void save(ConversationThread thread);
}
