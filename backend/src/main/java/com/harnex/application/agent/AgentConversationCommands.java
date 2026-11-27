package com.harnex.application.agent;
import java.util.Map;
import org.springframework.stereotype.Service;
import com.harnex.config.ProjectRuntime;
import com.harnex.run.ActiveAgentRegistry;
import com.harnex.run.ActiveAgentRegistry.PermissionModeUpdate;
import com.harnex.session.SessionStore;
import com.harnex.util.Ids;
/** Mode changes respect the live/reserved context boundary; idle persistence is a separate path. */
@Service @ProjectRuntime
public final class AgentConversationCommands {
    private final SessionStore store;
    private final ActiveAgentRegistry active;
    public AgentConversationCommands(SessionStore store, ActiveAgentRegistry active) { this.store = store; this.active = active; }
    public Map<String,Object> setMode(String id, String mode) {
        if (!Ids.isSafe(id)) throw new IllegalArgumentException("invalid conversationId");
        String normalised = switch (mode == null ? "" : mode.toLowerCase()) {
            case "yolo", "accept-edits", "ask" -> mode.toLowerCase(); default -> "ask";
        };
        PermissionModeUpdate runtime = active.setPermissionMode(id, normalised);
        boolean live = runtime == PermissionModeUpdate.LIVE, pending = runtime == PermissionModeUpdate.PENDING;
        boolean runtimeAccepted = live || pending, persisted = false;
        // Never save a cached thread concurrently with an active Agent's message mutations.
        if (runtime == PermissionModeUpdate.NONE) persisted = store.get(id).map(thread -> {
            thread.getState().setPermissionMode(normalised); store.save(thread); return true;
        }).orElse(false);
        return !runtimeAccepted && !persisted ? null : Map.of("permissionMode", normalised, "live", live, "pending", pending,
            "runtime", runtimeAccepted, "persisted", persisted);
    }
}
