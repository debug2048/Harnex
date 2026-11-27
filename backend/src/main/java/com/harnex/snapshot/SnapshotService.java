package com.harnex.snapshot;

import com.harnex.snapshot.SnapshotModels.*;
import com.harnex.snapshot.SnapshotStore.KnownFileState;
import com.harnex.snapshot.SnapshotStore.SnapshotIndexException;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.harnex.config.AgentConfig;
import com.harnex.config.ProjectRuntime;
import com.harnex.model.ConversationThread;
import com.harnex.model.ToolCall;
import com.harnex.util.Ids;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

/** Coordinates snapshot capture and restore; file operations and persistence have separate engines. */
@Slf4j @Component @ProjectRuntime
public class SnapshotService {
    public static final int MAX_SNAPSHOTS_PER_THREAD = SnapshotStore.MAX_SNAPSHOTS_PER_THREAD;
    private final SnapshotStore storage;
    private final SnapshotFiles fileEngine;
    private final SnapshotParticipants participants;
    private final SnapshotToolDescriptions descriptions;
    private final SnapshotSessions store;
    private final Path snapshotsRoot;
    private final AgentConfig.Snapshot snapCfg;
    @Autowired(required = false)
    private SnapshotArchive archive;
    public SnapshotService(AgentConfig cfg, SnapshotSessions store, SnapshotWorkspace workspace,
        SnapshotToolDescriptions descriptions, List<SnapshotParticipant> participants) {
        this.storage = new SnapshotStore(cfg); this.fileEngine = new SnapshotFiles(cfg, storage, workspace);
        this.store = store; this.descriptions = descriptions; this.participants = new SnapshotParticipants(participants);
        this.snapshotsRoot = storage.root(); this.snapCfg = cfg.getSnapshot();
    }
    @PostConstruct void init() { storage.initialize(); }
    public long takeManual(ConversationThread thread, String label) {
        return takeConversation(thread, "manual", label == null || label.isBlank() ? "manual" : label, null, null,
            null, "root", null, null, List.of());
    }

    public long takePreTool(ConversationThread thread, int iteration, List<String> toolSummaries) {
        return takeConversation(thread, "pre_tool", "pre-tool", null, iteration, null, "root", null, null,
            toolSummaries);
    }

    public SnapshotCaptureContext beginPreTool(ConversationThread thread, String runId, Integer iteration,
        List<ToolCall> calls) {
        List<String> summaries = descriptions.summaries(calls);
        long seq = takeConversation(thread, "pre_tool", "pre-tool", runId, iteration, null, "root", null, null,
            summaries);
        return seq > 0 ? new SnapshotCaptureContext(fileEngine, thread.getId(), thread.getId(), runId, seq, "root", null,
            null) : null;
    }

    public SnapshotCaptureContext beginSubagentPreTool(SnapshotCaptureContext parent, ConversationThread childThread,
        Integer iteration, List<ToolCall> calls) {
        if (parent == null || childThread == null || !Ids.isSafe(parent.rootThreadId)) {
            return null;
        }
        List<String> summaries = descriptions.summaries(calls);
        synchronized (storage.lockFor(parent.rootThreadId)) {
            try {
                Path threadDir = storage.ensureThreadDir(parent.rootThreadId);
                List<Snapshot> idx = storage.readIndex(threadDir);
                long seq = idx.isEmpty() ? 1L : idx.get(idx.size() - 1).seq + 1L;
                Snapshot s = new Snapshot();
                s.seq = seq;
                s.label = "pre-tool";
                s.kind = "pre_tool";
                s.runId = parent.runId;
                s.threadId = childThread.getId();
                s.rootThreadId = parent.rootThreadId;
                s.agentId = "subagent_" + childThread.getId();
                s.parentThreadId = parent.threadId;
                s.subagentThreadId = childThread.getId();
                s.takenAt = Instant.now().toString();
                s.conversationHash = null;
                s.conversationRestorable = false;
                s.fileRestorable = false;
                s.fileCoverage = "unverified";
                s.toolSummaries = SnapshotStore.sanitizeSnapshotStrings(summaries);
                s.warnings = new ArrayList<>();
                s.fileEntries = new ArrayList<>();
                s.iteration = iteration;
                s.msgCount = childThread.getMessages().size();
                idx.add(s);
                storage.pruneThread(idx, threadDir);
                storage.writeIndex(threadDir, idx);
                storage.enforceGlobalDiskBudget();
                return new SnapshotCaptureContext(fileEngine, childThread.getId(), parent.rootThreadId, parent.runId, seq,
                    s.agentId, parent.threadId, childThread.getId());
            } catch (Exception e) {
                log.warn("subagent snapshot take failed for root {} child {}: {}", parent.rootThreadId,
                    childThread.getId(), e.getMessage());
                return null;
            }
        }
    }

    public long takeRunStart(ConversationThread thread, String runId) {
        return takeConversation(thread, "run_start", "run-start", runId, null, null, "root", null, null, List.of());
    }

    public long takePreRestore(ConversationThread thread) {
        return takePreRestore(thread, null);
    }

    public long takePreRestore(ConversationThread thread, String runId) {
        return takeConversation(thread, "pre_restore", "pre-restore", runId, null, null, "root", null, null, List.of());
    }

    private SnapshotCaptureContext takePreRestore(ConversationThread thread, String runId, List<RestoreFilePlan> files) {
        long seq = takePreRestore(thread, runId);
        if (seq <= 0) {
            return null;
        }
        SnapshotCaptureContext ctx =
            new SnapshotCaptureContext(fileEngine, thread.getId(), thread.getId(), runId, seq, "root", null, null);
        for (RestoreFilePlan fp : files == null ? List.<RestoreFilePlan>of() : files) {
            if (fp == null || fp.path == null || "noop".equals(fp.action) || "skip".equals(fp.action)) {
                continue;
            }
            ctx.captureBefore(fileEngine.resolveRestorePlanPath(thread.getId(), fp));
        }
        return ctx;
    }

    public long takeBranchSeed(ConversationThread thread, String sourceThreadId, long sourceSeq) {
        return takeConversation(thread, "branch", "branch", null, null, null, "root", sourceThreadId, null,
            List.of("from " + sourceThreadId + "@" + sourceSeq));
    }

    private long takeConversation(ConversationThread thread, String kind, String label, String runId, Integer iteration,
        String toolCallId, String agentId, String parentThreadId, String subagentThreadId, List<String> toolSummaries) {
        if (thread == null || !Ids.isSafe(thread.getId())) {
            return -1;
        }
        synchronized (storage.lockFor(thread.getId())) {
            try {
                Path threadDir = storage.ensureThreadDir(thread.getId());
                ConversationSnapshotPayload payload =
                    snapCfg.isConversation() ? writeConversationPayload(threadDir, thread) : null;
                List<Snapshot> idx = storage.readIndex(threadDir);
                String previousConversationHash = idx.isEmpty() ? null : idx.get(idx.size() - 1).conversationHash;
                if (payload != null && Objects.equals(previousConversationHash, payload.manifestHash)
                    && !"pre_restore".equals(kind)
                    && !"pre_tool".equals(kind) && !"run_start".equals(kind)) {
                    return idx.get(idx.size() - 1).seq;
                }
                long seq = idx.isEmpty() ? 1L : idx.get(idx.size() - 1).seq + 1L;
                Snapshot s = new Snapshot();
                s.seq = seq;
                s.label = label == null ? kind : label;
                s.kind = kind;
                if ("run_start".equals(kind)) s.runBaselineComplete = true;
                s.runId = runId;
                s.threadId = thread.getId();
                s.rootThreadId = thread.getId();
                s.toolCallId = toolCallId;
                s.agentId = agentId;
                s.parentThreadId = parentThreadId;
                s.subagentThreadId = subagentThreadId;
                s.takenAt = Instant.now().toString();
                s.conversationHash = payload == null ? null : payload.manifestHash;
                s.conversationRestorable = payload != null;
                s.fileRestorable = false;
                s.fileCoverage = "unverified";
                s.toolSummaries = SnapshotStore.sanitizeSnapshotStrings(toolSummaries);
                s.warnings = new ArrayList<>();
                s.fileEntries = new ArrayList<>();
                s.iteration = iteration;
                s.msgCount = thread.getMessages().size();
                idx.add(s);
                storage.pruneThread(idx, threadDir);
                storage.writeIndex(threadDir, idx);
                storage.enforceGlobalDiskBudget();
                return seq;
            } catch (Exception e) {
                log.warn("snapshot take failed for thread {}: {}", thread.getId(), e.getMessage());
                return -1;
            }
        }
    }

    public List<Snapshot> list(String threadId) {
        return listOrThrow(threadId);
    }

    public List<Snapshot> listOrThrow(String threadId) {
        if (!Ids.isSafe(threadId)) {
            return List.of();
        }
        Path threadDir = snapshotsRoot.resolve(threadId);
        if (!Files.isDirectory(threadDir)) {
            return List.of();
        }
        List<Snapshot> idx = storage.readIndex(threadDir);
        participants.enrich(threadDir, idx, storage);
        Collections.reverse(idx);
        return idx;
    }

    public boolean discard(String threadId, long seq) {
        return storage.pruneOneSnapshot(threadId, seq) > 0;
    }

    public boolean restore(String threadId, long seq) {
        return restoreDetailed(threadId, seq).ok();
    }

    public RestoreResult restoreDetailed(String threadId, long seq) {
        RestoreResponse r = restore(threadId, seq, RestoreRequest.conversationOnly());
        return new RestoreResult(r.restored, r.conversationRestored, r.filesRestored,
            r.restored ? null : (r.reason == null ? "restore_failed" : r.reason));
    }

    public RestorePlanResponse restorePlan(String threadId, long seq, RestorePlanRequest request) {
        RestoreMode mode = RestoreMode.from(request == null ? null : request.mode);
        Set<String> pathFilter = request == null || request.paths == null ? null : new HashSet<>(request.paths);
        RestorePlanResponse out = new RestorePlanResponse();
        out.seq = seq;
        out.mode = mode.value;
        out.warnings = new ArrayList<>();
        out.files = new ArrayList<>();
        out.conflicts = new ArrayList<>();
        if (!Ids.isSafe(threadId)) {
            out.canRestoreFiles = false;
            out.warnings.add("invalid_thread_id");
            return out;
        }
        if (archive != null) out.historyRevision = archive.revision(threadId);
        Path threadDir = snapshotsRoot.resolve(threadId);
        List<Snapshot> idx;
        try {
            idx = storage.readIndex(threadDir);
        } catch (SnapshotIndexException e) {
            out.canRestoreFiles = false;
            out.warnings.add("snapshot_index_unreadable");
            return out;
        }
        Snapshot target = storage.findBySeq(idx, seq);
        if (target == null) {
            out.canRestoreFiles = false;
            out.warnings.add("snapshot_not_found");
            return out;
        }
        out.conversationRestorable = target.conversationRestorable && target.conversationHash != null
            && !target.conversationHash.isBlank();
        if (target.warnings != null) out.warnings.addAll(target.warnings);
        if (archive != null && out.conversationRestorable) {
            try { archive.validate(storage.readConversationPayload(threadDir,target.conversationHash).archive); }
            catch (Exception unavailable) { out.conversationRestorable = false; out.warnings.add("snapshot_archive_unavailable"); }
        }
        out.fileCoverage = target.fileCoverage == null ? "unverified" : target.fileCoverage;
        List<FileSnapshotEntry> restoreEntries = storage.filterEntries(target.fileEntries, pathFilter);
        if ("run_start".equals(target.kind) && !restoreEntries.isEmpty()) {
            out.fileCoverage = storage.runStartCoverageFor(idx, target, restoreEntries);
        }
        out.canRestoreFiles = !restoreEntries.isEmpty() && !"unverified".equals(out.fileCoverage);
        if (!mode.includesFiles()) {
            return out;
        }
        if (!out.canRestoreFiles) {
            out.warnings.add("snapshot_files_not_restorable");
            return out;
        }
        Map<String, KnownFileState> knownAfter = storage.knownAfterStates(idx, target);
        for (FileSnapshotEntry e : restoreEntries) {
            RestoreFilePlan fp = fileEngine.planFile(threadId, e, knownAfter);
            out.files.add(fp);
            if (fp.conflict) {
                out.conflicts.add(fp);
            }
        }
        if (out.files.stream().noneMatch(fp -> fp != null && !"skip".equals(fp.action))) {
            out.canRestoreFiles = false;
            if (!out.warnings.contains("snapshot_files_not_restorable")) {
                out.warnings.add("snapshot_files_not_restorable");
            }
        }
        return out;
    }

    public RestoreResponse replayRestore(String threadId, long seq, RestoreRequest request) {
        return archive == null ? null : archive.replay(threadId,seq,request);
    }

    public RestoreResponse restore(String threadId, long seq, RestoreRequest request) {
        if (!Ids.isSafe(threadId)) return restoreCurrent(threadId,seq,request);
        synchronized (storage.lockFor(threadId)) {
            if (archive != null) {
                RestoreResponse replay = archive.replay(threadId,seq,request);
                if (replay != null) return replay;
            }
            RestoreResponse result = restoreCurrent(threadId,seq,request);
            if (archive != null) archive.complete(threadId,seq,request,result);
            return result;
        }
    }

    private RestoreResponse restoreCurrent(String threadId, long seq, RestoreRequest request) {
        RestoreMode mode = RestoreMode.from(request == null ? null : request.mode);
        boolean force = request != null && request.force;
        RestoreResponse out = new RestoreResponse();
        out.restored = false;
        out.conversationRestored = false;
        out.filesRestored = false;
        out.fileCoverage = "unverified";
        out.conflicts = new ArrayList<>();
        out.warnings = new ArrayList<>();
        out.failedFiles = new ArrayList<>();
        out.restoredFileCount = 0;
        out.skippedFileCount = 0;
        if (!Ids.isSafe(threadId)) {
            out.reason = "invalid_thread_id";
            return out;
        }
        synchronized (storage.lockFor(threadId)) {
            Optional<ConversationThread> tOpt = store.get(threadId);
            if (tOpt.isEmpty()) {
                out.reason = "not_found";
                return out;
            }
            Path threadDir = snapshotsRoot.resolve(threadId);
            List<Snapshot> idx;
            try {
                idx = storage.readIndex(threadDir);
            } catch (SnapshotIndexException e) {
                out.reason = "snapshot_index_unreadable";
                return out;
            }
            Snapshot target = storage.findBySeq(idx, seq);
            if (target == null) {
                out.reason = "not_found";
                return out;
            }
            RestorePlanResponse plan = restorePlan(threadId, seq,
                new RestorePlanRequest(mode.value, request == null ? null : request.paths));
            out.fileCoverage = plan.fileCoverage;
            if (plan.warnings != null) {
                out.warnings.addAll(plan.warnings);
            }
            if (mode == RestoreMode.FILES_ONLY && !plan.canRestoreFiles) {
                out.reason = "files_not_restorable";
                return out;
            }
            if (mode.includesFiles() && !force && plan.conflicts != null && !plan.conflicts.isEmpty()) {
                out.conflicts = plan.conflicts;
                out.reason = "conflict";
                return out;
            }
            ConversationThread current = tOpt.get();
            if (mode.includesConversation()
                && (!target.conversationRestorable || target.conversationHash == null || target.conversationHash.isBlank())) {
                out.reason = "conversation_not_restorable";
                return out;
            }
            ConversationRestoreData conversationData = null;
            if (mode.includesConversation()) {
                try {
                    conversationData = loadConversationRestoreData(threadDir, target.conversationHash);
                    if (archive != null) archive.validateRestore(threadId,conversationData.payload.archive,request);
                } catch (SnapshotArchive.Failure e) {
                    out.reason = e.code(); out.warnings.add(e.getMessage()); return out;
                } catch (Exception e) {
                    out.reason = "conversation_blob_unreadable";
                    return out;
                }
            }
            if (mode.includesFiles()) {
                try {
                    fileEngine.validateRestoreFileBlobs(threadDir, plan.files);
                } catch (Exception e) {
                    out.reason = "file_blob_unreadable";
                    out.warnings.add(e.getMessage());
                    return out;
                }
            }
            SnapshotCaptureContext preRestore = takePreRestore(current, null, mode.includesFiles() ? plan.files : List.of());
            if (preRestore == null) {
                out.reason = "pre_restore_failed";
                out.warnings.add("pre_restore_failed");
                return out;
            }
            if (archive != null) archive.begin(threadId,seq,request);
            if (mode.includesConversation()) {
                try {
                    if (archive != null) {
                        var receipt = archive.restore(threadId,conversationData.payload.archive,request);
                        out.historyRevision = receipt.historyRevision(); out.conversationId = threadId; out.leafId = conversationData.payload.archive.leafId();
                    }
                    applyConversation(threadId, current, conversationData);
                    if (archive != null) current.getState().setConversationLeafId(conversationData.payload.archive.leafId());
                    store.save(current);
                    out.conversationRestored = true;
                } catch (Exception e) {
                    out.reason = "conversation_restore_failed";
                    out.warnings.add(e.getMessage());
                    return out;
                }
            }
            if (mode.includesFiles()) {
                for (RestoreFilePlan fp : plan.files == null ? List.<RestoreFilePlan>of() : plan.files) {
                    if (fp == null) {
                        continue;
                    }
                    if ("skip".equals(fp.action)) {
                        out.skippedFileCount++;
                        continue;
                    }
                    if ("noop".equals(fp.action)) {
                        continue;
                    }
                    if (fp.conflict && !force) {
                        out.skippedFileCount++;
                        continue;
                    }
                    try {
                        fileEngine.applyFileRestore(threadId, threadDir, fp);
                        if ("restore".equals(fp.action) || "delete".equals(fp.action)) {
                            out.restoredFileCount++;
                        }
                    } catch (Exception e) {
                        out.failedFiles.add(Map.of("path", fp.path, "reason", e.getMessage() == null ? "io" : e.getMessage()));
                    }
                }
                fileEngine.recordPreRestoreAfterHashes(preRestore, plan.files);
                out.filesRestored = out.restoredFileCount > 0 && out.failedFiles.isEmpty();
                if (!out.failedFiles.isEmpty()) {
                    out.warnings.add(out.failedFiles.size() + " file restore failed, see failedFiles");
                }
            }
            out.restored = out.conversationRestored || out.restoredFileCount > 0 || (mode == RestoreMode.FILES_ONLY && out.failedFiles.isEmpty());
            return out;
        }
    }

    public String branch(String sourceThreadId, long seq, String newTitle) {
        return branch(sourceThreadId,seq,newTitle,UUID.randomUUID().toString());
    }

    public String branch(String sourceThreadId, long seq, String newTitle, String commandId) {
        if (!Ids.isSafe(sourceThreadId)) {
            return null;
        }
        synchronized (storage.lockFor(sourceThreadId)) {
            try {
                Optional<ConversationThread> srcOpt = store.get(sourceThreadId);
                if (srcOpt.isEmpty()) {
                    return null;
                }
                Path threadDir = snapshotsRoot.resolve(sourceThreadId);
                Snapshot target = storage.findBySeq(threadDir, seq);
                if (target == null || target.conversationHash == null) {
                    return null;
                }
                ConversationPayload p = storage.readConversationPayload(threadDir, target.conversationHash);
                ConversationThread fork = new ConversationThread();
                if (archive != null) fork.setId(archive.forkId(commandId));
                fork.setTitle(newTitle == null || newTitle.isBlank() ? "branch@" + seq : newTitle);
                var context = participants.prepare(threadDir, p, storage, SnapshotParticipant.Phase.CONTEXT);
                SnapshotParticipants.restore(context, fork);
                if (archive != null) {
                    if (store.get(fork.getId()).isPresent()) {
                        archive.fork(p.archive,fork.getId(),fork.getTitle(),commandId); return fork.getId();
                    }
                    fork.getState().setConversationLeafId(p.archive.leafId());
                }
                var resources = participants.prepare(threadDir, p, storage, SnapshotParticipant.Phase.RESOURCE);
                store.save(fork);
                if (archive != null) archive.fork(p.archive,fork.getId(),fork.getTitle(),commandId);
                SnapshotParticipants.restore(resources, fork);
                takeBranchSeed(fork, sourceThreadId, seq);
                return fork.getId();
            } catch (SnapshotIndexException e) {
                throw e;
            } catch (SnapshotArchive.Failure e) {
                throw e;
            } catch (Exception e) {
                log.warn("snapshot branch failed (thread={} seq={}): {}", sourceThreadId, seq, e.getMessage());
                return null;
            }
        }
    }

    private ConversationSnapshotPayload writeConversationPayload(Path threadDir, ConversationThread thread) throws IOException {
        Files.createDirectories(threadDir.resolve("blobs").resolve("conversations"));
        ConversationPayload manifest = new ConversationPayload();
        participants.capture(threadDir, thread, storage, manifest);
        if (archive != null) manifest.archive = archive.capture(thread.getId());
        byte[] bytes = storage.encode(manifest);
        String manifestHash = SnapshotStore.sha256(bytes);
        storage.writeBlob(threadDir.resolve("blobs").resolve("conversations").resolve(manifestHash + ".json"), bytes);
        ConversationSnapshotPayload payload = new ConversationSnapshotPayload();
        payload.manifestHash = manifestHash; payload.approxBytes = bytes.length; return payload;
    }

    private ConversationRestoreData loadConversationRestoreData(Path directory, String hash) throws IOException {
        var manifest = storage.readConversationPayload(directory, hash);
        return new ConversationRestoreData(manifest, participants.prepare(directory, manifest, storage, null));
    }

    private void applyConversation(String threadId, ConversationThread target, ConversationRestoreData data) throws IOException {
        SnapshotParticipants.restore(data.restorations, target);
    }
    public RunFileDiff diffFromRunBaseline(String threadId, FileSnapshotEntry baseline, Path currentPath)
        throws IOException { return fileEngine.diffFromRunBaseline(threadId, baseline, currentPath); }

    public void captureGitBefore(SnapshotCaptureContext ctx, String relativePath, byte[] beforeBytes) { fileEngine.captureGitBefore(ctx, relativePath, beforeBytes); }

    public void recordGitCreated(SnapshotCaptureContext ctx, String relativePath, Path currentPath) { fileEngine.recordGitCreated(ctx, relativePath, currentPath); }

    public void warn(SnapshotCaptureContext ctx, String warning) { fileEngine.warn(ctx, warning); }

    public boolean captureBefore(SnapshotCaptureContext ctx, Path path) { return fileEngine.captureBefore(ctx, path); }

    public List<Path> captureDirectoryBefore(SnapshotCaptureContext ctx, Path directory) { return fileEngine.captureDirectoryBefore(ctx, directory); }

    public void recordAfterHash(SnapshotCaptureContext ctx, Path path) { fileEngine.recordAfterHash(ctx, path); }

    public void finalizeCoverage(String threadId, long seq, List<? extends SnapshotToolOutcome> results) { fileEngine.finalizeCoverage(threadId, seq, results); }

    public void finalizeAborted(String threadId, long seq, String reason) { fileEngine.finalizeAborted(threadId, seq, reason); }

    public void purge(String threadId) { storage.purge(threadId); }

    private static class ConversationSnapshotPayload {
        String manifestHash;
        long approxBytes;
    }
    private record ConversationRestoreData(ConversationPayload payload, List<SnapshotParticipant.Restoration> restorations) {}
}
