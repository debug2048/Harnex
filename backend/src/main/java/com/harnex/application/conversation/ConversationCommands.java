package com.harnex.application.conversation;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import com.harnex.artifact.ArtifactAttachments;
import com.harnex.conversation.*;
import com.harnex.execution.ScopeIdentity;
import com.harnex.run.IdempotencyReceiptStore;
import com.harnex.run.ProjectConversationLocks;
import com.harnex.run.RunCoordinator;
import com.harnex.util.Ids;

/** History mutations own version checks, idempotency and execution reservations outside HTTP adapters. */
@Service
public final class ConversationCommands {
    private final ConversationRepository archive;
    private final ScopeIdentity scope;
    private final RunCoordinator runs;
    private final ArtifactAttachments attachments;
    private final ProjectConversationLocks ownership;
    private final ConversationFactStore facts;
    public ConversationCommands(ConversationRepository archive, ScopeIdentity scope, RunCoordinator runs,
        ArtifactAttachments attachments, ProjectConversationLocks ownership, ConversationFactStore facts) {
        this.archive = archive; this.scope = scope; this.runs = runs;
        this.attachments = attachments; this.ownership = ownership; this.facts = facts;
    }
    public List<ConversationFactStore.Fact> activeFacts(String id, String leaf) {
        return factStore().active(scope.scopeId(), id, factLeaf(id, leaf));
    }
    public ConversationFactStore.Fact registerFact(String id, String leaf, String sourceMessageId, long sourceRevision,
        String key, String qualifier, String quote, String supersedes) {
        return owned(id, () -> factStore().register(scope.scopeId(), id, factLeaf(id, leaf),
            sourceMessageId, sourceRevision, key, qualifier, quote, supersedes));
    }
    public CommitReceipt title(String id, String commandId, String title, Long revision) {
        return owned(id, () -> archive.updateTitle(new ConversationRepository.UpdateTitle(scope.scopeId(), id, operation(commandId), title, revision)));
    }
    public CommitReceipt fork(String id, String commandId, String leaf, String title) {
        String operation = operation(commandId);
        String destination = "fork_" + IdempotencyReceiptStore.requestHash(commandId).substring(0, 32);
        return archive.forkConversation(new ConversationRepository.ForkConversation(scope.scopeId(), destination, operation, id, leaf, title));
    }
    public CommitReceipt selectBranch(String id, String commandId, String leaf, Long revision) {
        String operation = operation(commandId);
        return mutate(id, operation, () -> archive.selectBranch(new ConversationRepository.SelectBranch(scope.scopeId(), id, operation, leaf, revision)));
    }
    public CommitReceipt revise(String id, String messageId, String commandId, Long revision, List<ContentPart> content) {
        String operation = operation(commandId);
        return mutate(id, operation, () -> {
            var original = archive.findMessage(scope.scopeId(), id, messageId).orElseThrow(() -> new ConversationException("message_not_found", "message not found"));
            if (original.role() != MessageRecord.Role.USER) throw new ConversationException("message_not_editable", "Only user messages can be revised");
            if (content.stream().anyMatch(part -> part.type() == ContentPart.Type.IMAGE_OPERATION_REF)) throw new ConversationException("bad_request", "Image operation references are server-owned");
            attachments.validate(content.stream().filter(part -> part.type() == ContentPart.Type.ARTIFACT_REF).map(ContentPart::artifactId).toList());
            return archive.reviseMessage(new ConversationRepository.ReviseMessage(scope.scopeId(), id, operation, messageId, revision, content));
        });
    }
    public CommitReceipt delete(String id, String commandId, Long revision) {
        return owned(id, () -> {
            // Persist the tombstone before cancellation, so late output cannot resurrect the conversation.
            CommitReceipt receipt = archive.deleteConversation(new ConversationRepository.DeleteConversation(scope.scopeId(), id, operation(commandId), revision));
            runs.cancelThread(id); return receipt;
        });
    }
    private <T> T owned(String id, Supplier<T> action) { return ownership == null ? action.get() : ownership.mutate(id, action); }
    private <T> T mutate(String id, String operation, Supplier<T> action) {
        if (archive.findOperation(scope.scopeId(), operation).isPresent()) return action.get();
        var reservation = runs.tryReserveConversationMutation(id);
        if (reservation == null) throw new ConversationException("conversation_busy", "Stop the current task before changing its conversation branch");
        try (reservation) { return action.get(); }
    }
    private ConversationFactStore factStore() {
        if (facts == null) throw new ConversationException("memory_unavailable", "Conversation fact storage is unavailable");
        return facts;
    }
    private String factLeaf(String id, String requested) {
        var meta = archive.loadConversation(scope.scopeId(), id)
            .orElseThrow(() -> new ConversationException("conversation_not_found", "Conversation is unavailable"));
        String leaf = requested == null ? meta.activeLeafId() : requested;
        if (leaf != null && archive.findMessageHeader(scope.scopeId(), id, leaf).isEmpty()) {
            throw new ConversationException("message_not_found", "Selected conversation branch is unavailable");
        }
        return leaf;
    }
    private static String operation(String commandId) {
        if (!Ids.isSafeCallId(commandId)) throw new IllegalArgumentException("commandId is required");
        return "conversation_" + IdempotencyReceiptStore.requestHash(Map.of("commandId", commandId)).substring(0, 32);
    }
}
