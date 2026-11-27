package com.harnex.web.api.snapshot;
import com.harnex.snapshot.SnapshotStore;
import com.harnex.snapshot.SnapshotModels;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.harnex.config.ProjectRuntime;
import com.harnex.conversation.ConversationException;
import com.harnex.contract.StrictRequest;
import com.harnex.snapshot.SnapshotService;
import com.harnex.snapshot.SnapshotArchive;
import com.harnex.application.snapshot.SnapshotCommands;
import com.harnex.util.Ids;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

/**
 * Snapshot / undo / branch endpoints.
 *
 * <ul>
 * <li>{@code GET /api/threads/{id}/snapshots} \u2014 list (newest first)</li>
 * <li>{@code POST /api/threads/{id}/snapshots?label=...} \u2014 take a manual snapshot</li>
 * <li>{@code POST /api/threads/{id}/snapshots/{seq}/restore} \u2014 in-place undo to that snapshot</li>
 * <li>{@code POST /api/threads/{id}/snapshots/{seq}/branch?title=...}\u2014 fork into a NEW thread</li>
 * </ul>
 */
@RestController
@ProjectRuntime
@RequestMapping("/api/v1/agent/conversations/{id}/snapshots")
public class SnapshotController {

    private final SnapshotService snapshots;
    private final SnapshotCommands commands;

    public SnapshotController(SnapshotService snapshots, SnapshotCommands commands) {
        this.snapshots = snapshots; this.commands = commands;
    }

    @GetMapping
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = SnapshotModels.Snapshot.class))))
    public ResponseEntity<?> list(@PathVariable String id) {
        if (!Ids.isSafe(id)) {
            return ResponseEntity.badRequest().build();
        }
        try {
            return ResponseEntity.ok(snapshots.listOrThrow(id));
        } catch (SnapshotStore.SnapshotIndexException e) {
            return ResponseEntity.status(500).body(Map.of("error", "snapshot index is unreadable",
                "reason", "snapshot_index_unreadable"));
        }
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> take(@PathVariable String id, @RequestParam(required = false) String label) {
        if (!Ids.isSafe(id)) return ResponseEntity.badRequest().build();
        try {
            Long seq = commands.take(id, label);
            return seq == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(Map.of("seq", seq));
        } catch (SnapshotCommands.Busy busy) {
            return ResponseEntity.status(409).body(Map.of("snapshotted", false, "error",
                "thread is currently running an agent — manual snapshot is unsafe while the loop is mutating messages/workspace; cancel the run or wait for it to finish",
                "reason", "thread_busy"));
        }
    }

    @PostMapping("/{seq}/restore")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SnapshotModels.RestoreResponse.class)))
    public ResponseEntity<?> restore(@PathVariable String id, @PathVariable long seq, @RequestBody SnapshotModels.RestoreRequest request) {
        if (!Ids.isSafe(id)) return ResponseEntity.badRequest().build();
        try {
            var outcome = commands.restore(id, seq, request);
            var result = outcome.response();
            if (outcome.replayed()) return ResponseEntity.status(result.restored ? 200 : 409).body(result);
            if (result.restored) return ResponseEntity.ok(result);
            String reason = result.reason == null ? "unknown" : result.reason;
            int status = "not_found".equals(reason) ? 404 : Set.of("conflict", "history_conflict", "restore_outcome_unknown").contains(reason) ? 409 : 400;
            return ResponseEntity.status(status).body(result);
        } catch (SnapshotCommands.Busy busy) {
            return ResponseEntity.status(409).body(Map.of("restored", false, "error",
                "thread is currently running an agent — cancel the run before restoring, or use /branch to fork into a new thread instead",
                "reason", "thread_busy"));
        }
    }

    @PostMapping("/{seq}/restore-plan")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SnapshotModels.RestorePlanResponse.class)))
    public ResponseEntity<?> restorePlan(@PathVariable String id, @PathVariable long seq,
        @RequestBody SnapshotModels.RestorePlanRequest request) {
        if (!Ids.isSafe(id)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(snapshots.restorePlan(id, seq, request));
    }

    @PostMapping("/{seq}/branch")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = BranchResponse.class)))
    public ResponseEntity<Map<String, Object>> branch(@PathVariable String id, @PathVariable long seq,
        @RequestBody BranchRequest request) {
        if (!Ids.isSafe(id)) {
            return ResponseEntity.badRequest().build();
        }
        try {
            String forkId = commands.branch(id, seq, request.title(), request.commandId());
            return forkId != null ? ResponseEntity.ok(Map.of("conversationId", forkId))
                : ResponseEntity.status(404).body(Map.of("error", "snapshot or thread not found"));
        } catch (SnapshotStore.SnapshotIndexException e) {
            return ResponseEntity.status(500).body(Map.of("error", "snapshot index is unreadable",
                "reason", "snapshot_index_unreadable"));
        }
    }
    @Schema(name = "WorkspaceSnapshotBranchRequest", requiredProperties = {"commandId"})
    public record BranchRequest(String commandId, String title) implements StrictRequest {}
    @Schema(name = "WorkspaceSnapshotBranchResult", requiredProperties = {"conversationId"})
    public record BranchResponse(String conversationId) {}
    @ExceptionHandler({ConversationException.class, SnapshotArchive.Failure.class})
    public ResponseEntity<?> historyFailure(RuntimeException failure) {
        String code = failure instanceof SnapshotArchive.Failure snapshot ? snapshot.code() : ((ConversationException)failure).code();
        int status = Set.of("history_conflict","idempotency_conflict").contains(code) ? 409
            : "conversation_deleted".equals(code) ? 410 : 400;
        return ResponseEntity.status(status).body(Map.of("error",Map.of("code",code,"message",failure.getMessage())));
    }
}
