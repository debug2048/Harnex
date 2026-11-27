package com.harnex.snapshot;
import com.harnex.util.FileDiffRenderer;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.harnex.contract.StrictRequest;
import com.harnex.util.FileDiffRenderer.FileDiff;

import io.swagger.v3.oas.annotations.media.Schema;

import lombok.Data;

/** Persisted and public snapshot data. Storage and orchestration share these values without depending on each other. */
public final class SnapshotModels {
    private SnapshotModels() {}

    public record RestoreResult(boolean ok, boolean messagesRestored, boolean workspaceRestored, String reason) {
    }

    public enum RestoreMode {
        CONVERSATION_ONLY("conversation_only"), FILES_ONLY("files_only"), CONVERSATION_AND_FILES("conversation_and_files");

        final String value;

        RestoreMode(String value) {
            this.value = value;
        }

        boolean includesConversation() {
            return this == CONVERSATION_ONLY || this == CONVERSATION_AND_FILES;
        }

        boolean includesFiles() {
            return this == FILES_ONLY || this == CONVERSATION_AND_FILES;
        }

        static RestoreMode from(String value) {
            if ("files_only".equals(value)) {
                return FILES_ONLY;
            }
            if ("conversation_and_files".equals(value)) {
                return CONVERSATION_AND_FILES;
            }
            return CONVERSATION_ONLY;
        }
    }

    public record RunFileDiff(boolean beforeExists, boolean afterExists, FileDiff diff) {
    }

    @Data
    @Schema(name = "WorkspaceSnapshot", requiredProperties = {"seq"})
    public static class Snapshot {
        public long seq;
        public String label;
        public String kind;
        public String runId;
        public String threadId;
        public String rootThreadId;
        public String toolCallId;
        public String agentId;
        public String parentThreadId;
        public String subagentThreadId;
        public String takenAt;
        public String conversationHash;
        public boolean conversationRestorable;
        public boolean fileRestorable;
        public String fileCoverage;
        public List<String> toolSummaries = new ArrayList<>();
        public List<String> warnings = new ArrayList<>();
        public List<FileSnapshotEntry> fileEntries = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(hidden = true)
        public Boolean runBaselineComplete;
        public Object vcs;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public Integer iteration;
        public int msgCount;
    }

    @Data
    public static class FileSnapshotEntry {
        public String scope;
        public String path;
        public boolean existed;
        public String beforeHash;
        public Boolean afterExisted;
        public String afterHash;
        public Long beforeSize;
        public Long afterSize;
        public Long beforeMtime;
        public String changeType;
        public Integer linesAdded;
        public Integer linesDeleted;
        public boolean diffAvailable;
        public boolean diffBinary;
        public boolean diffWhitespaceOnly;
        public boolean diffTruncated;
        public boolean skipped;
        public String skippedReason;
        public String threadId;
        public String agentId;
        public String parentThreadId;
        public String subagentThreadId;
    }

    @Data
    public static class ConversationPayload {
        public SnapshotArchive.Reference archive;
        public String messagesHash;
        public String stateHash;
        public String todosHash;
        public String model;
        public String provider;
        public String reasoningEffort;
        public List<String> toolsets = new ArrayList<>();
        public Map<String, Object> todosMeta = new LinkedHashMap<>();
    }

    @Data
    @Schema(name = "WorkspaceSnapshotRestorePlanRequest")
    public static class RestorePlanRequest {
        public String mode = "conversation_only";
        public List<String> paths;

        public RestorePlanRequest() {
        }

        public RestorePlanRequest(String mode, List<String> paths) {
            this.mode = mode;
            this.paths = paths;
        }
    }

    @Data
    @Schema(name = "WorkspaceSnapshotRestoreRequest", requiredProperties = {"commandId"})
    public static class RestoreRequest implements StrictRequest {
        public String commandId;
        public Long expectedHistoryRevision;
        public String mode = "conversation_only";
        public boolean force;
        public List<String> paths;

        public static RestoreRequest conversationOnly() {
            RestoreRequest r = new RestoreRequest();
            r.mode = "conversation_only";
            return r;
        }
    }

    @Data
    @Schema(name = "WorkspaceSnapshotRestorePlan", requiredProperties = {"seq","mode"})
    public static class RestorePlanResponse {
        public Long historyRevision;
        public long seq;
        public String mode;
        public boolean conversationRestorable;
        public String fileCoverage;
        public boolean canRestoreFiles;
        public List<String> warnings;
        public List<RestoreFilePlan> files;
        public List<RestoreFilePlan> conflicts;
    }

    @Data
    public static class RestoreFilePlan {
        public String scope;
        public String path;
        public String action;
        public boolean conflict;
        public String reason;
        public String beforeHash;
        public String changeType;
        public Integer linesAdded;
        public Integer linesDeleted;
        public boolean diffAvailable;
        public boolean diffBinary;
        public boolean diffWhitespaceOnly;
        public boolean diffTruncated;
    }

    @Data
    @Schema(name = "WorkspaceSnapshotRestoreResult")
    public static class RestoreResponse {
        public String conversationId;
        public Long historyRevision;
        public String leafId;
        public boolean restored;
        public boolean conversationRestored;
        public boolean filesRestored;
        public String fileCoverage;
        public List<RestoreFilePlan> conflicts;
        public List<String> warnings;
        public int restoredFileCount;
        public int skippedFileCount;
        public List<Map<String, Object>> failedFiles;
        public String reason;
    }
}
