package com.harnex.snapshot;

import com.harnex.snapshot.SnapshotModels.*;
import com.harnex.snapshot.SnapshotStore.KnownFileState;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.harnex.config.AgentConfig;
import com.harnex.snapshot.SnapshotWorkspace.Zone;
import com.harnex.util.FileDiffRenderer;
import com.harnex.util.FileDiffRenderer.FileDiff;
import com.harnex.util.Ids;

import lombok.extern.slf4j.Slf4j;

/** File restore planning, coverage and before/after capture; persistence is owned by SnapshotStore. */
@Slf4j
public final class SnapshotFiles {
    private final SnapshotStore storage;
    private final SnapshotWorkspace vp;
    private final AgentConfig.Snapshot snapCfg;
    private final AgentConfig.Workspace workspaceCfg;
    private static final String SCOPE_WORKSPACE = "workspace", SCOPE_OUTSIDE = "outside";
    public SnapshotFiles(AgentConfig cfg, SnapshotStore storage, SnapshotWorkspace vp) {
        this.storage = storage; this.vp = vp; this.snapCfg = cfg.getSnapshot(); this.workspaceCfg = cfg.getWorkspace();
    }
    Object pathLockFor(String runId, Path path) { return storage.pathLockFor(runId, path); }
    /**
     * Render the final task-local diff from the first before-image captured for a
     * path to its current workspace content. This deliberately does not use Git
     * HEAD, because the file may already have been dirty when the Run started.
     */
    public RunFileDiff diffFromRunBaseline(String threadId, FileSnapshotEntry baseline, Path currentPath)
        throws IOException {
        if (!Ids.isSafe(threadId) || baseline == null || baseline.skipped
            || !SCOPE_WORKSPACE.equals(baseline.scope)) {
            throw new IOException("run baseline is unavailable");
        }
        Path threadDir = storage.root().resolve(threadId);
        boolean beforeExists = baseline.existed;
        boolean afterExists = Files.isRegularFile(currentPath, LinkOption.NOFOLLOW_LINKS);
        byte[] beforeBytes = beforeExists
            ? Files.readAllBytes(storage.verifyFileBlob(threadDir, baseline.beforeHash))
            : new byte[0];
        byte[] afterBytes;
        try {
            afterBytes = afterExists ? readFileForCapture(currentPath) : new byte[0];
        } catch (CaptureSkippedException e) {
            throw new IOException("current file cannot be diffed: " + e.reason, e);
        }

        FileDiff diff;
        try {
            diff = FileDiffRenderer.compute(baseline.path,
                decodeUtf8ForDiff(beforeBytes), decodeUtf8ForDiff(afterBytes));
        } catch (CharacterCodingException e) {
            diff = new FileDiff();
            diff.path = baseline.path;
            diff.beforeBytes = beforeBytes.length;
            diff.afterBytes = afterBytes.length;
            diff.unchanged = beforeExists == afterExists && SnapshotStore.sha256(beforeBytes).equals(SnapshotStore.sha256(afterBytes));
            diff.binary = !diff.unchanged;
            diff.unifiedDiff = diff.unchanged ? "" : "[binary content; task diff suppressed]";
        }
        // Empty create/delete changes existence even though their text bodies compare equal.
        if (beforeExists != afterExists) {
            diff.unchanged = false;
        }
        return new RunFileDiff(beforeExists, afterExists, diff);
    }

    public void captureGitBefore(SnapshotCaptureContext ctx, String relativePath, byte[] beforeBytes) {
        if (ctx == null || relativePath == null || relativePath.isBlank() || beforeBytes == null
            || !snapCfg.isFileRollback()) {
            return;
        }
        String rel = relativePath.replace('\\', '/');
        Path abs = vp.getProjectRoot().resolve(rel).normalize();
        if (vp.classify(abs, ctx.threadId) == Zone.RED) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "red_zone_not_captured");
            return;
        }
        synchronized (storage.pathLockFor(ctx.runId, abs)) {
            synchronized (storage.indexLockFor(ctx.rootThreadId)) {
                try {
                    Path threadDir = storage.ensureThreadDir(ctx.rootThreadId);
                    List<Snapshot> idx = storage.readIndex(threadDir);
                    Snapshot s = storage.findBySeq(idx, ctx.seq);
                    if (s == null || storage.findFileEntry(s, SCOPE_WORKSPACE, rel) != null) {
                        return;
                    }
                    if (s.fileEntries == null) {
                        s.fileEntries = new ArrayList<>();
                    }
                    if (s.fileEntries.size() >= snapCfg.getMaxFilesPerSnapshot()) {
                        storage.addWarning(s, "max_files_per_snapshot");
                        storage.writeIndex(threadDir, idx);
                        return;
                    }
                    FileSnapshotEntry e = new FileSnapshotEntry();
                    e.scope = SCOPE_WORKSPACE;
                    e.path = rel;
                    e.threadId = ctx.threadId;
                    e.agentId = ctx.agentId;
                    e.parentThreadId = ctx.parentThreadId;
                    e.subagentThreadId = ctx.subagentThreadId;
                    e.existed = true;
                    String policySkip = skipReasonForPolicy(abs, new SnapshotPath(SCOPE_WORKSPACE, rel, abs));
                    if (policySkip != null) {
                        e.skipped = true;
                        e.skippedReason = policySkip;
                        storage.addWarning(s, policySkip);
                    } else if (snapCfg.getMaxFileBytes() > 0 && beforeBytes.length > snapCfg.getMaxFileBytes()) {
                        e.beforeSize = (long)beforeBytes.length;
                        e.skipped = true;
                        e.skippedReason = "too_large";
                    } else {
                        e.beforeSize = (long)beforeBytes.length;
                        e.beforeHash = SnapshotStore.sha256(beforeBytes);
                        storage.writeFileBlob(threadDir, e.beforeHash, beforeBytes);
                    }
                    if (e.skippedReason != null) {
                        SnapshotStore.markSkippedSummary(e);
                    }
                    s.fileEntries.add(e);
                    storage.writeIndex(threadDir, idx);
                } catch (Exception e) {
                    storage.addWarning(ctx.rootThreadId, ctx.seq, "git_capture_failed:" + e.getMessage());
                }
            }
        }
    }

    public void recordGitCreated(SnapshotCaptureContext ctx, String relativePath, Path currentPath) {
        if (ctx == null || relativePath == null || relativePath.isBlank() || currentPath == null
            || !snapCfg.isFileRollback()) {
            return;
        }
        String rel = relativePath.replace('\\', '/');
        Path abs = currentPath.toAbsolutePath().normalize();
        if (vp.classify(abs, ctx.threadId) == Zone.RED) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "red_zone_not_captured");
            return;
        }
        synchronized (storage.pathLockFor(ctx.runId, abs)) {
            synchronized (storage.indexLockFor(ctx.rootThreadId)) {
                try {
                    Path threadDir = storage.ensureThreadDir(ctx.rootThreadId);
                    List<Snapshot> idx = storage.readIndex(threadDir);
                    Snapshot s = storage.findBySeq(idx, ctx.seq);
                    if (s == null || storage.findFileEntry(s, SCOPE_WORKSPACE, rel) != null) {
                        return;
                    }
                    if (s.fileEntries == null) {
                        s.fileEntries = new ArrayList<>();
                    }
                    if (s.fileEntries.size() >= snapCfg.getMaxFilesPerSnapshot()) {
                        storage.addWarning(s, "max_files_per_snapshot");
                        storage.writeIndex(threadDir, idx);
                        return;
                    }
                    FileSnapshotEntry e = new FileSnapshotEntry();
                    e.scope = SCOPE_WORKSPACE;
                    e.path = rel;
                    e.threadId = ctx.threadId;
                    e.agentId = ctx.agentId;
                    e.parentThreadId = ctx.parentThreadId;
                    e.subagentThreadId = ctx.subagentThreadId;
                    e.existed = false;
                    e.afterExisted = Files.exists(abs, LinkOption.NOFOLLOW_LINKS);
                    String policySkip = skipReasonForPolicy(abs, new SnapshotPath(SCOPE_WORKSPACE, rel, abs));
                    if (policySkip != null) {
                        e.skipped = true;
                        e.skippedReason = policySkip;
                        storage.addWarning(s, policySkip);
                    } else if (!Files.isRegularFile(abs, LinkOption.NOFOLLOW_LINKS)) {
                        e.skipped = true;
                        e.skippedReason = "not_regular_file";
                    } else {
                        long size = Files.size(abs);
                        if (snapCfg.getMaxFileBytes() > 0 && size > snapCfg.getMaxFileBytes()) {
                            e.skipped = true;
                            e.skippedReason = "too_large";
                        } else {
                            try {
                                e.afterHash = SnapshotStore.sha256(readFileForCapture(abs));
                                populateDiffSummary(threadDir, e, abs);
                            } catch (CaptureSkippedException cse) {
                                e.skipped = true;
                                e.skippedReason = cse.reason;
                            }
                        }
                    }
                    if (e.skippedReason != null) {
                        SnapshotStore.markSkippedSummary(e);
                    }
                    s.fileEntries.add(e);
                    updateRunBaselineAfter(idx, s, threadDir, e, abs);
                    storage.writeIndex(threadDir, idx);
                } catch (Exception e) {
                    storage.addWarning(ctx.rootThreadId, ctx.seq, "git_created_capture_failed:" + e.getMessage());
                }
            }
        }
    }

    public void warn(SnapshotCaptureContext ctx, String warning) {
        if (ctx != null) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, warning);
        }
    }

    public boolean captureBefore(SnapshotCaptureContext ctx, Path path) {
        if (ctx == null || path == null || !snapCfg.isFileRollback()) {
            return true;
        }
        synchronized (storage.pathLockFor(ctx.runId, path)) {
            return captureBeforeWithHeldPathLock(ctx, path);
        }
    }

    public List<Path> captureDirectoryBefore(SnapshotCaptureContext ctx, Path directory) {
        if (ctx == null || directory == null || !snapCfg.isFileRollback()) {
            return List.of();
        }
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            if (!snapshotWritable(ctx, snapshotPath(root))) {
                return List.of();
            }
        } catch (Exception e) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "directory_capture_failed:" + e.getMessage());
            return List.of();
        }
        List<Path> captured = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root)) {
            Iterator<Path> it = paths.filter(p -> !p.equals(root))
                .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).iterator();
            while (it.hasNext()) {
                if (currentFileEntryCount(ctx) >= snapCfg.getMaxFilesPerSnapshot()) {
                    storage.addWarning(ctx.rootThreadId, ctx.seq, "max_files_per_snapshot");
                    break;
                }
                Path file = it.next().toAbsolutePath().normalize();
                if (captureBefore(ctx, file)) {
                    captured.add(file);
                }
            }
        } catch (Exception e) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "directory_capture_failed:" + e.getMessage());
        }
        return captured;
    }

    public void recordAfterHash(SnapshotCaptureContext ctx, Path path) {
        if (ctx == null || path == null) {
            return;
        }
        synchronized (storage.pathLockFor(ctx.runId, path)) {
            recordAfterHashWithHeldPathLock(ctx, path);
        }
    }

    public void finalizeCoverage(String threadId, long seq, List<? extends SnapshotToolOutcome> results) {
        boolean bashRisk = results != null && results.stream().anyMatch(r -> "bash".equals(r.getToolName()));
        updateCoverage(threadId, seq, false, bashRisk ? "bash_partial" : null, bashRisk);
    }

    public void finalizeAborted(String threadId, long seq, String reason) {
        updateCoverage(threadId, seq, true, reason == null ? "aborted" : reason, false);
    }

    boolean captureBeforeWithHeldPathLock(SnapshotCaptureContext ctx, Path path) {
        if (ctx == null || path == null || !snapCfg.isFileRollback()) {
            return true;
        }
        return captureBeforeLocked(ctx, path.toAbsolutePath().normalize());
    }

    void recordAfterHashWithHeldPathLock(SnapshotCaptureContext ctx, Path path) {
        if (ctx == null || path == null) {
            return;
        }
        Path abs = path.toAbsolutePath().normalize();
        try {
            SnapshotPath sp = snapshotPath(abs);
            boolean afterExisted = Files.exists(abs, LinkOption.NOFOLLOW_LINKS);
            String afterHash = hashPathIfRegular(abs);
            Path threadDir = storage.ensureThreadDir(ctx.rootThreadId);
            synchronized (storage.indexLockFor(ctx.rootThreadId)) {
                List<Snapshot> idx = storage.readIndex(threadDir);
                Snapshot s = storage.findBySeq(idx, ctx.seq);
                if (s == null) {
                    return;
                }
                FileSnapshotEntry entry = storage.findFileEntry(s, sp.scope(), sp.path());
                if (entry == null) {
                    return;
                }
                entry.afterExisted = afterExisted;
                entry.afterHash = afterHash;
                populateDiffSummary(threadDir, entry, abs);
                updateRunBaselineAfter(idx, s, threadDir, entry, abs);
                storage.writeIndex(threadDir, idx);
            }
        } catch (Exception e) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "record_after_failed:" + e.getMessage());
        }
    }

    void updateRunBaselineAfter(List<Snapshot> idx, Snapshot snapshot, Path threadDir,
        FileSnapshotEntry entry, Path path) {
        storage.retainRunBaselines(idx);
        for (Snapshot baseline : idx) {
            if (!"run_start".equals(baseline.kind) || baseline.seq >= snapshot.seq
                || !Objects.equals(snapshot.runId, baseline.runId)) continue;
            FileSnapshotEntry first = storage.findFileEntry(baseline, SnapshotStore.scopeOf(entry), entry.path);
            if (first != null) {
                first.afterExisted = entry.afterExisted;
                first.afterHash = entry.afterHash;
                populateDiffSummary(threadDir, first, path);
            }
        }
    }

    int currentFileEntryCount(SnapshotCaptureContext ctx) {
        synchronized (storage.indexLockFor(ctx.rootThreadId)) {
            try {
                Path threadDir = storage.ensureThreadDir(ctx.rootThreadId);
                Snapshot s = storage.findBySeq(storage.readIndex(threadDir), ctx.seq);
                return SnapshotStore.fileEntryCount(s);
            } catch (Exception e) {
                storage.addWarning(ctx.rootThreadId, ctx.seq, "directory_capture_failed:" + e.getMessage());
                return snapCfg.getMaxFilesPerSnapshot();
            }
        }
    }

    boolean captureBeforeLocked(SnapshotCaptureContext ctx, Path path) {
        try {
            Path threadDir = storage.ensureThreadDir(ctx.rootThreadId);
            SnapshotPath sp = snapshotPath(path);
            if (!snapshotWritable(ctx, sp)) {
                return false;
            }
            synchronized (storage.indexLockFor(ctx.rootThreadId)) {
                List<Snapshot> idx = storage.readIndex(threadDir);
                Snapshot s = storage.findBySeq(idx, ctx.seq);
                if (s == null) {
                    return false;
                }
                FileSnapshotEntry existing = storage.findFileEntry(s, sp.scope(), sp.path());
                if (existing != null) {
                    return SnapshotStore.isCaptureUsable(existing);
                }
                if (SnapshotStore.fileEntryCount(s) >= snapCfg.getMaxFilesPerSnapshot()) {
                    appendTooManyFilesEntry(threadDir, idx, s, sp);
                    return false;
                }
            }
            FileSnapshotEntry e = new FileSnapshotEntry();
            e.scope = sp.scope();
            e.path = sp.path();
            e.threadId = ctx.threadId;
            e.agentId = ctx.agentId;
            e.parentThreadId = ctx.parentThreadId;
            e.subagentThreadId = ctx.subagentThreadId;
            String policySkip = skipReasonForPolicy(path, sp);
            if (policySkip != null) {
                e.existed = Files.exists(path, LinkOption.NOFOLLOW_LINKS);
                e.skipped = true;
                e.skippedReason = policySkip;
            }
            e.existed = Files.exists(path, LinkOption.NOFOLLOW_LINKS);
            if (!e.skipped && e.existed) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    e.skipped = true;
                    e.skippedReason = "not_regular_file";
                } else {
                    long size = Files.size(path);
                    e.beforeSize = size;
                    e.beforeMtime = Files.getLastModifiedTime(path).toMillis();
                    if (snapCfg.getMaxFileBytes() > 0 && size > snapCfg.getMaxFileBytes()) {
                        e.skipped = true;
                        e.skippedReason = "too_large";
                    } else {
                        try {
                            byte[] bytes = readFileForCapture(path);
                            e.beforeHash = SnapshotStore.sha256(bytes);
                            storage.writeFileBlob(threadDir, e.beforeHash, bytes);
                        } catch (CaptureSkippedException cse) {
                            e.skipped = true;
                            e.skippedReason = cse.reason;
                        }
                    }
                }
            }
            synchronized (storage.indexLockFor(ctx.rootThreadId)) {
                List<Snapshot> idx = storage.readIndex(threadDir);
                Snapshot s = storage.findBySeq(idx, ctx.seq);
                if (s == null) {
                    return false;
                }
                FileSnapshotEntry existing = storage.findFileEntry(s, sp.scope(), sp.path());
                if (existing != null) {
                    return SnapshotStore.isCaptureUsable(existing);
                }
                if (SnapshotStore.fileEntryCount(s) >= snapCfg.getMaxFilesPerSnapshot()) {
                    appendTooManyFilesEntry(threadDir, idx, s, sp);
                    return false;
                }
                if (s.fileEntries == null) {
                    s.fileEntries = new ArrayList<>();
                }
                if (e.skippedReason != null) {
                    SnapshotStore.markSkippedSummary(e);
                    storage.addWarning(s, e.skippedReason);
                }
                s.fileEntries.add(e);
                storage.writeIndex(threadDir, idx);
            }
            return SnapshotStore.isCaptureUsable(e);
        } catch (Exception e) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "capture_failed:" + e.getMessage());
            return false;
        }
    }

    String skipReasonForPolicy(Path absPath, SnapshotPath path) {
        GitignoreScope gitignoreScope = gitignoreScope(absPath, path);
        if (matchesPolicyGlob(snapCfg.getExcludeGlobs(), path == null ? null : path.path(),
            gitignoreScope == null ? null : gitignoreScope.rel())) {
            return "excluded";
        }
        if (snapCfg.isRespectGitignore() && gitignoreScope != null
            && !matchesPolicyGlob(snapCfg.getProtectGlobs(), path == null ? null : path.path(), gitignoreScope.rel())
            && isIgnoredByGitignore(gitignoreScope)) {
            return "excluded";
        }
        return null;
    }

    GitignoreScope gitignoreScope(Path absPath, SnapshotPath path) {
        if (path == null || path.path() == null || path.path().isBlank()) {
            return null;
        }
        if (SCOPE_OUTSIDE.equals(path.scope())) {
            Path root = findNearestGitRoot(absPath);
            if (root == null) {
                return null;
            }
            Path abs = absPath.toAbsolutePath().normalize();
            String rel = root.relativize(abs).toString().replace('\\', '/');
            return new GitignoreScope(root, rel);
        }
        Path root = vp.getProjectRoot().toAbsolutePath().normalize();
        return new GitignoreScope(root, path.path());
    }

    boolean isIgnoredByGitignore(GitignoreScope scope) {
        Boolean gitIgnored = checkGitIgnore(scope.root(), scope.rel());
        if (gitIgnored != null) {
            return gitIgnored;
        }
        return isIgnoredByGitignoreFile(scope.root(), scope.rel());
    }

    boolean isIgnoredByGitignoreFile(Path root, String rel) {
        Path gitignore = root.resolve(".gitignore");
        if (!Files.isRegularFile(gitignore)) {
            return false;
        }
        try {
            boolean ignored = false;
            for (String raw : Files.readAllLines(gitignore)) {
                String line = raw == null ? "" : raw.trim();
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                boolean negated = line.startsWith("!");
                if (negated) {
                    line = line.substring(1).trim();
                }
                if (line.isBlank()) {
                    continue;
                }
                if (matchesGitignorePattern(line, rel)) {
                    ignored = !negated;
                }
            }
            return ignored;
        } catch (Exception e) {
            return false;
        }
    }

    Path findNearestGitRoot(Path path) {
        if (path == null) {
            return null;
        }
        Path cursor = path.toAbsolutePath().normalize();
        if (!Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.getParent();
        }
        while (cursor != null) {
            if (Files.exists(cursor.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    Boolean checkGitIgnore(Path root, String rel) { return vp.checkGitIgnore(root, rel); }

    static boolean matchesGitignorePattern(String pattern, String rel) {
        if (pattern == null || pattern.isBlank() || rel == null || rel.isBlank()) {
            return false;
        }
        String p = pattern.trim().replace('\\', '/');
        String r = rel.replace('\\', '/');
        boolean anchored = p.startsWith("/");
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (p.endsWith("/")) {
            String dir = p.substring(0, p.length() - 1);
            return matchesGlob(dir + "/**", r) || (!anchored && matchesGlob("**/" + dir + "/**", r));
        }
        if (!anchored && !p.contains("/")) {
            String name = r.contains("/") ? r.substring(r.lastIndexOf('/') + 1) : r;
            return matchesGlob(p, name) || matchesGlob("**/" + p, r);
        }
        return matchesGlob(p, r) || (!anchored && matchesGlob("**/" + p, r));
    }

    byte[] readFileForCapture(Path path) throws CaptureSkippedException {
        long timeoutMs = snapCfg.getCaptureTimeoutMs();
        if (timeoutMs <= 0) {
            try {
                return Files.readAllBytes(path);
            } catch (AccessDeniedException ade) {
                throw new CaptureSkippedException("permission_denied", ade);
            } catch (IOException ioe) {
                throw new CaptureSkippedException("unknown", ioe);
            }
        }
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "snapshot-capture");
            t.setDaemon(true);
            return t;
        });
        Future<byte[]> future = exec.submit(() -> Files.readAllBytes(path));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new CaptureSkippedException("timeout", te);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof AccessDeniedException ade) {
                throw new CaptureSkippedException("permission_denied", ade);
            }
            if (cause instanceof IOException ioe) {
                throw new CaptureSkippedException("unknown", ioe);
            }
            throw new CaptureSkippedException("unknown", ee);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new CaptureSkippedException("timeout", ie);
        } finally {
            exec.shutdownNow();
        }
    }

    static boolean matchesAnyGlob(List<String> patterns, String rel) {
        if (patterns == null || patterns.isEmpty()) {
            return false;
        }
        for (String pattern : patterns) {
            if (matchesGlob(pattern, rel)) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesPolicyGlob(List<String> patterns, String primary, String secondary) {
        return matchesAnyGlob(patterns, primary) || (secondary != null && !Objects.equals(primary, secondary)
            && matchesAnyGlob(patterns, secondary));
    }

    static boolean matchesGlob(String pattern, String rel) {
        if (pattern == null || pattern.isBlank() || rel == null || rel.isBlank()) {
            return false;
        }
        String p = pattern.trim().replace('\\', '/');
        String r = rel.replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (p.endsWith("/")) {
            p = p + "**";
        }
        return Pattern.matches(globToRegex(p), r);
    }

    static String globToRegex(String glob) {
        StringBuilder out = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                boolean doublestar = i + 1 < glob.length() && glob.charAt(i + 1) == '*';
                if (doublestar) {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        out.append("(?:.*/)?");
                    } else {
                        out.append(".*");
                    }
                } else {
                    out.append("[^/]*");
                }
            } else if (c == '?') {
                out.append("[^/]");
            } else if (".()[]{}+$^|".indexOf(c) >= 0) {
                out.append('\\').append(c);
            } else {
                out.append(c);
            }
        }
        out.append('$');
        return out.toString();
    }

    void appendTooManyFilesEntry(Path threadDir, List<Snapshot> idx, Snapshot s, SnapshotPath path)
        throws IOException {
        if (s.fileEntries == null) {
            s.fileEntries = new ArrayList<>();
        }
        FileSnapshotEntry skipped = new FileSnapshotEntry();
        skipped.scope = path.scope();
        skipped.path = path.path();
        skipped.skipped = true;
        skipped.skippedReason = "too_many_files";
        SnapshotStore.markSkippedSummary(skipped);
        s.fileEntries.add(skipped);
        storage.addWarning(s, "max_files_per_snapshot");
        storage.writeIndex(threadDir, idx);
    }

    void updateCoverage(String threadId, long seq, boolean aborted, String reason, boolean bashRisk) {
        if (!Ids.isSafe(threadId)) {
            return;
        }
        synchronized (storage.lockFor(threadId)) {
            try {
                Path threadDir = storage.ensureThreadDir(threadId);
                List<Snapshot> idx = storage.readIndex(threadDir);
                Snapshot s = storage.findBySeq(idx, seq);
                if (s == null) {
                    return;
                }
                if (reason != null) {
                    storage.addWarning(s, reason);
                }
                int ok = 0;
                int skipped = 0;
                for (FileSnapshotEntry e : s.fileEntries == null ? List.<FileSnapshotEntry>of() : s.fileEntries) {
                    if (e.skipped || (e.existed && e.beforeHash == null)) {
                        skipped++;
                    } else {
                        ok++;
                    }
                }
                s.fileRestorable = ok > 0;
                if (bashRisk && ok > 0) {
                    s.fileCoverage = "partial";
                } else if (bashRisk) {
                    s.fileCoverage = "unverified";
                } else {
                    s.fileCoverage = SnapshotStore.coverageFor(s.fileEntries, aborted);
                }
                storage.writeIndex(threadDir, idx);
            } catch (Exception e) {
                log.debug("snapshot finalize failed {} seq={}: {}", threadId, seq, e.getMessage());
            }
        }
    }

    RestoreFilePlan planFile(String threadId, FileSnapshotEntry e, Map<String, KnownFileState> knownAfter) {
        RestoreFilePlan fp = new RestoreFilePlan();
        fp.scope = SnapshotStore.scopeOf(e);
        fp.path = e.path;
        SnapshotStore.copyDiffSummary(e, fp);
        fp.conflict = false;
        if (e.skipped) {
            fp.action = "skip";
            fp.reason = e.skippedReason;
            return fp;
        }
        if (e.existed && (e.beforeHash == null || e.beforeHash.isBlank())) {
            fp.action = "skip";
            fp.reason = "missing_before_hash";
            return fp;
        }
        Path p = resolveSnapshotEntryPath(threadId, e);
        String boundaryReason = restoreBoundarySkipReason(threadId, p);
        if (boundaryReason != null) {
            fp.action = "skip";
            fp.reason = boundaryReason;
            return fp;
        }
        boolean currentExists = Files.exists(p, LinkOption.NOFOLLOW_LINKS);
        String current = hashPathIfRegular(p);
        KnownFileState known = knownAfter.getOrDefault(SnapshotStore.snapshotPathKey(e), KnownFileState.EMPTY);
        if (!e.existed) {
            fp.action = "delete";
            if (!currentExists) {
                fp.action = "noop";
            } else if (Boolean.TRUE.equals(e.afterExisted) && e.afterHash != null && Objects.equals(current, e.afterHash)) {
                // safe delete
            } else if (current != null && known.hashes.contains(current)) {
                // safe delete after later AI writes in the same run
            } else {
                fp.conflict = true;
                fp.reason = "new_file_changed_after_snapshot";
            }
            return fp;
        }
        if (Objects.equals(current, e.beforeHash)) {
            fp.action = "noop";
        } else if (!currentExists && Boolean.FALSE.equals(e.afterExisted)) {
            fp.action = "restore";
            fp.beforeHash = e.beforeHash;
        } else if (!currentExists && known.deleted) {
            fp.action = "restore";
            fp.beforeHash = e.beforeHash;
        } else if (current != null && known.hashes.contains(current)) {
            fp.action = "restore";
            fp.beforeHash = e.beforeHash;
        } else if (Boolean.TRUE.equals(e.afterExisted) && e.afterHash != null && Objects.equals(current, e.afterHash)) {
            fp.action = "restore";
            fp.beforeHash = e.beforeHash;
        } else {
            fp.action = "restore";
            fp.beforeHash = e.beforeHash;
            fp.conflict = true;
            fp.reason = "current_file_changed";
        }
        return fp;
    }

    void validateRestoreFileBlobs(Path threadDir, List<RestoreFilePlan> files) throws IOException {
        for (RestoreFilePlan fp : files == null ? List.<RestoreFilePlan>of() : files) {
            if (fp == null || !"restore".equals(fp.action)) {
                continue;
            }
            storage.verifyFileBlob(threadDir, fp.beforeHash);
        }
    }

    void recordPreRestoreAfterHashes(SnapshotCaptureContext preRestore, List<RestoreFilePlan> files) {
        if (preRestore == null) {
            return;
        }
        for (RestoreFilePlan fp : files == null ? List.<RestoreFilePlan>of() : files) {
            if (fp == null || fp.path == null || "noop".equals(fp.action) || "skip".equals(fp.action)) {
                continue;
            }
            preRestore.recordAfterHash(resolveRestorePlanPath(preRestore.threadId, fp));
        }
        finalizeCoverage(preRestore.rootThreadId, preRestore.seq, List.of());
    }

    void applyFileRestore(String threadId, Path threadDir, RestoreFilePlan fp) throws IOException {
        if (fp == null || "noop".equals(fp.action) || "skip".equals(fp.action)) {
            return;
        }
        Path target = resolveRestorePlanPath(threadId, fp);
        if ("delete".equals(fp.action)) {
            Files.deleteIfExists(target);
            return;
        }
        if (fp.beforeHash == null) {
            throw new IOException("missing beforeHash");
        }
        Path blob = storage.verifyFileBlob(threadDir, fp.beforeHash);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString() + ".", ".restore");
        boolean promoted = false;
        try {
            Files.copy(blob, tmp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            promoted = true;
        } finally {
            if (!promoted) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    SnapshotPath snapshotPath(Path p) {
        Path root = vp.getProjectRoot().toAbsolutePath().normalize();
        Path abs = p.toAbsolutePath().normalize();
        if (abs.startsWith(root)) {
            return new SnapshotPath(SCOPE_WORKSPACE, root.relativize(abs).toString().replace('\\', '/'), abs);
        }
        return new SnapshotPath(SCOPE_OUTSIDE, abs.toString().replace('\\', '/'), abs);
    }

    boolean snapshotWritable(SnapshotCaptureContext ctx, SnapshotPath path) {
        Zone zone = vp.classify(path.absolutePath(), ctx.threadId);
        if (zone == Zone.RED) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "red_zone_not_captured");
            return false;
        }
        if (zone == Zone.YELLOW && !outsideWritesAllowed()) {
            storage.addWarning(ctx.rootThreadId, ctx.seq, "outside_write_disabled");
            return false;
        }
        return true;
    }

    String restoreBoundarySkipReason(String threadId, Path path) {
        Zone zone = vp.classify(path, threadId);
        if (zone == Zone.RED) {
            return "red_zone";
        }
        if (zone == Zone.YELLOW && !outsideWritesAllowed()) {
            return "outside_write_disabled";
        }
        return null;
    }

    boolean outsideWritesAllowed() {
        String policy = workspaceCfg == null ? "ask" : workspaceCfg.getOutsideWritePolicy();
        return !"deny".equalsIgnoreCase(policy == null ? "ask" : policy.trim());
    }

    Path resolveSnapshotEntryPath(String threadId, FileSnapshotEntry e) {
        if (SCOPE_OUTSIDE.equals(SnapshotStore.scopeOf(e))) {
            return Path.of(e.path).toAbsolutePath().normalize();
        }
        return vp.workspaceFor(threadId).resolve(e.path).normalize();
    }

    Path resolveRestorePlanPath(String threadId, RestoreFilePlan fp) {
        if (SCOPE_OUTSIDE.equals(SnapshotStore.normalizeScope(fp == null ? null : fp.scope))) {
            return Path.of(fp.path).toAbsolutePath().normalize();
        }
        return vp.workspaceFor(threadId).resolve(fp.path).normalize();
    }

    void populateDiffSummary(Path threadDir, FileSnapshotEntry e, Path afterPath) {
        if (e == null || e.skipped) {
            SnapshotStore.markSkippedSummary(e);
            return;
        }
        boolean beforeExists = e.existed;
        boolean afterExists = Boolean.TRUE.equals(e.afterExisted);
        e.changeType = changeType(beforeExists, afterExists, e.beforeHash, e.afterHash);
        e.diffAvailable = false;
        e.diffBinary = false;
        e.diffWhitespaceOnly = false;
        e.diffTruncated = false;
        e.linesAdded = null;
        e.linesDeleted = null;
        try {
            byte[] beforeBytes = beforeExists && e.beforeHash != null && !e.beforeHash.isBlank()
                ? Files.readAllBytes(threadDir.resolve("blobs").resolve("files").resolve(e.beforeHash + ".blob"))
                : new byte[0];
            if (afterExists && Files.isRegularFile(afterPath, LinkOption.NOFOLLOW_LINKS)) {
                e.afterSize = Files.size(afterPath);
                if (e.afterHash == null || (snapCfg.getMaxFileBytes() > 0 && e.afterSize > snapCfg.getMaxFileBytes())) {
                    e.diffBinary = true;
                    return;
                }
            } else if (!afterExists) {
                e.afterSize = 0L;
            } else {
                e.diffBinary = true;
                return;
            }
            byte[] afterBytes = afterExists ? readFileForCapture(afterPath) : new byte[0];
            String beforeText = decodeUtf8ForDiff(beforeBytes);
            String afterText = decodeUtf8ForDiff(afterBytes);
            FileDiff diff = FileDiffRenderer.compute(e.path, beforeText, afterText);
            e.diffAvailable = !diff.binary;
            e.diffBinary = diff.binary;
            e.diffWhitespaceOnly = diff.whitespaceOnly;
            e.diffTruncated = diff.truncated;
            if (!diff.binary) {
                e.linesAdded = diff.added;
                e.linesDeleted = diff.removed;
            }
        } catch (Exception ex) {
            e.diffAvailable = false;
            e.diffBinary = true;
            if (afterExists) {
                try {
                    e.afterSize = Files.size(afterPath);
                } catch (Exception ignored) {
                }
            } else {
                e.afterSize = 0L;
            }
        }
    }

    static String decodeUtf8ForDiff(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    static String changeType(boolean beforeExists, boolean afterExists, String beforeHash, String afterHash) {
        if (!beforeExists && afterExists) {
            return "created";
        }
        if (beforeExists && !afterExists) {
            return "deleted";
        }
        if (beforeExists && afterExists && Objects.equals(beforeHash, afterHash)) {
            return "unchanged";
        }
        if (beforeExists && afterExists) {
            return "modified";
        }
        return "noop";
    }

    String hashPathIfRegular(Path p) {
        try {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            long size = Files.size(p);
            if (snapCfg.getMaxFileBytes() > 0 && size > snapCfg.getMaxFileBytes()) {
                return null;
            }
            return SnapshotStore.sha256(readFileForCapture(p));
        } catch (Exception e) {
            return null;
        }
    }
    private static class CaptureSkippedException extends Exception {
        final String reason;

        CaptureSkippedException(String reason, Throwable cause) {
            super(reason, cause);
            this.reason = reason;
        }
    }
    private record SnapshotPath(String scope, String path, Path absolutePath) {
    }
    private record GitignoreScope(Path root, String rel) {
    }
}
