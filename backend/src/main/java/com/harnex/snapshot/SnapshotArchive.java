package com.harnex.snapshot;

/** Public-history participation; repository and idempotency persistence are supplied by its owning domain. */
public interface SnapshotArchive {
    record Reference(String scopeId, String conversationId, String leafId, long historyRevision, String fingerprint) {}
    record Restored(long historyRevision) {}
    Reference capture(String conversationId);
    void validate(Reference reference);
    void validateRestore(String id, Reference reference, SnapshotModels.RestoreRequest request);
    Restored restore(String id, Reference reference, SnapshotModels.RestoreRequest request);
    void fork(Reference reference, String destination, String title, String commandId);
    long revision(String id);
    String forkId(String commandId);
    SnapshotModels.RestoreResponse replay(String id, long seq, SnapshotModels.RestoreRequest request);
    void begin(String id, long seq, SnapshotModels.RestoreRequest request);
    void complete(String id, long seq, SnapshotModels.RestoreRequest request, SnapshotModels.RestoreResponse result);
    final class Failure extends RuntimeException {
        private final String code;
        public Failure(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
}
