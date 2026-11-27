package com.harnex.web.api.agent;

import com.harnex.todo.TodoStore;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.harnex.config.ProjectRuntime;
import com.harnex.application.agent.AgentConversationCommands;
import com.harnex.util.Ids;

/** Agent controls. Complete history and branches belong to ConversationsController. */
@RestController
@ProjectRuntime
@RequestMapping("/api/v1/agent/conversations")
public class AgentConversationController {
    private final TodoStore todoStore;

    private final AgentConversationCommands commands;
    public AgentConversationController(AgentConversationCommands commands, TodoStore todoStore) {
        this.todoStore = todoStore; this.commands = commands;
    }

    @GetMapping("/{id}/todos")
    public ResponseEntity<List<Map<String, Object>>> todos(@PathVariable String id) {
        if (!Ids.isSafe(id)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(todoStore.snapshot(id));
    }

    /**
     * Set the per-thread permission mode. Accepted values: {@code ask | accept-edits | yolo}. Anything else is
     * normalised to {@code ask}. The dangerous-pattern denylist still applies under all modes.
     */
    @PutMapping("/{id}/mode")
    public ResponseEntity<Map<String, Object>> setMode(@PathVariable String id, @RequestParam("mode") String mode) {
        if (!Ids.isSafe(id)) {
            return ResponseEntity.badRequest().build();
        }
        var result = commands.setMode(id, mode);
        return result == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(result);
    }

}
