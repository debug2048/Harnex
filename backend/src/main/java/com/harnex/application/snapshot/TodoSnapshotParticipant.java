package com.harnex.application.snapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.core.type.TypeReference;
import com.harnex.config.ProjectRuntime;
import com.harnex.model.ConversationThread;
import com.harnex.snapshot.*;
import com.harnex.snapshot.SnapshotModels.ConversationPayload;
import com.harnex.todo.TodoStore;
/** Todo storage remains independent of snapshot consumers; this application adapter supplies its participation. */
@Component @ProjectRuntime
public final class TodoSnapshotParticipant implements SnapshotParticipant {
    private static final TypeReference<List<Map<String,Object>>> TODOS = new TypeReference<>() {};
    private final TodoStore todos;
    public TodoSnapshotParticipant(TodoStore todos) { this.todos = todos; }
    @Override public String id() { return "todo"; }
    @Override public Phase phase() { return Phase.RESOURCE; }
    @Override public void capture(Path directory, ConversationThread thread, SnapshotStore storage, ConversationPayload manifest) throws IOException {
        var items = todos.snapshot(thread.getId());
        manifest.todosHash = storage.writeJsonBlob(directory, "conversations/todos", items);
        manifest.todosMeta = Map.of("itemCount", items.size(), "completedCount",
            items.stream().filter(item -> "completed".equals(String.valueOf(item.get("status")))).count());
    }
    @Override public Restoration prepare(Path directory, ConversationPayload manifest, SnapshotStore storage) throws IOException {
        if (manifest.todosHash == null) return target -> {};
        var items = storage.readJsonBlob(directory, "conversations/todos", manifest.todosHash, TODOS);
        return target -> todos.restoreSnapshot(target.getId(), items);
    }
}
