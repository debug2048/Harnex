package com.harnex.snapshot;

import com.harnex.snapshot.SnapshotModels.*;


import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;





public final class SnapshotCaptureContext {
    private final SnapshotFiles service;
    public final String threadId;
    public final String rootThreadId;
    public final String runId;
    public final long seq;
    public final String agentId;
    public final String parentThreadId;
    public final String subagentThreadId;

    SnapshotCaptureContext(SnapshotFiles service, String threadId, String rootThreadId, String runId, long seq,
        String agentId, String parentThreadId, String subagentThreadId) {
        this.service = service;
        this.threadId = threadId;
        this.rootThreadId = rootThreadId == null ? threadId : rootThreadId;
        this.runId = runId;
        this.seq = seq;
        this.agentId = agentId;
        this.parentThreadId = parentThreadId;
        this.subagentThreadId = subagentThreadId;
    }

    public boolean captureBefore(Path path) {
        return service.captureBefore(this, path);
    }

    public List<Path> captureDirectoryBefore(Path directory) {
        return service.captureDirectoryBefore(this, directory);
    }

    public boolean captureBeforeLocked(Path path) {
        return service.captureBeforeWithHeldPathLock(this, path);
    }

    public void recordAfterHash(Path path) {
        service.recordAfterHash(this, path);
    }

    public void recordAfterHashLocked(Path path) {
        service.recordAfterHashWithHeldPathLock(this, path);
    }

    public void captureGitBefore(String relativePath, byte[] beforeBytes) {
        service.captureGitBefore(this, relativePath, beforeBytes);
    }

    public void recordGitCreated(String relativePath, Path currentPath) {
        service.recordGitCreated(this, relativePath, currentPath);
    }

    public void warn(String warning) {
        service.warn(this, warning);
    }

    public <T> T withPathLock(Path path, Callable<T> action) throws Exception {
        synchronized (service.pathLockFor(runId, path)) {
            return action.call();
        }
    }

    public SnapshotCaptureContext forSubagent(String childThreadId) {
        return new SnapshotCaptureContext(service, childThreadId, rootThreadId, runId, seq,
            "subagent_" + childThreadId, threadId, childThreadId);
    }
}
