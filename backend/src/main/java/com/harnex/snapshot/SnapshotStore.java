package com.harnex.snapshot;

import com.harnex.snapshot.SnapshotModels.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.harnex.config.AgentConfig;
import com.harnex.util.Ids;

import lombok.extern.slf4j.Slf4j;

/** Content-addressed blobs, atomic indexes, shared locks and bounded retention. No business service lives here. */
@Slf4j
public final class SnapshotStore {
    public static final int MAX_SNAPSHOTS_PER_THREAD = 50;
    private static final long DISK_BUDGET_CHECK_INTERVAL_MS = 5_000L;
    private static final long GC_NEW_BLOB_GRACE_MS = 30_000L;
    private static final String SCOPE_WORKSPACE = "workspace";
    private static final String SCOPE_OUTSIDE = "outside";
    private static final ObjectMapper M =
        new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final TypeReference<List<Snapshot>> SNAPSHOT_LIST = new TypeReference<>() {};
    private final Path snapshotsRoot;
    private final AgentConfig.Snapshot snapCfg;
    private final ConcurrentMap<String, Object> threadLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> pathLocks = new ConcurrentHashMap<>();
    private volatile long lastDiskBudgetCheckMs;
    public SnapshotStore(AgentConfig cfg) {
        snapshotsRoot = Paths.get(cfg.getDataDir(), "agent/snapshots"); snapCfg = cfg.getSnapshot();
    }
    Path root() { return snapshotsRoot; }
    void initialize() {
        try { Files.createDirectories(snapshotsRoot); }
        catch (IOException failure) { log.warn("Snapshot store initialization failed: {}", failure.getMessage()); }
    }
    public byte[] encode(Object value) throws IOException { return M.writeValueAsBytes(value); }
    Object lockFor(String threadId) {
        return threadLocks.computeIfAbsent(threadId, k -> new Object());
    }

    Object indexLockFor(String threadId) {
        return lockFor(threadId);
    }

    Object pathLockFor(String runId, Path path) {
        String key = (runId == null || runId.isBlank() ? "run" : runId) + ":"
            + path.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        return pathLocks.computeIfAbsent(key, k -> new Object());
    }

    public void purge(String threadId) {
        if (!Ids.isSafe(threadId)) {
            return;
        }
        synchronized (lockFor(threadId)) {
            try {
                Path threadDir = snapshotsRoot.resolve(threadId);
                if (Files.exists(threadDir)) {
                    FileUtils.deleteDirectory(threadDir.toFile());
                }
            } catch (Exception e) {
                log.debug("snapshot purge for {} failed: {}", threadId, e.getMessage());
            }
        }
    }

    static boolean isCaptureUsable(FileSnapshotEntry e) {
        return e != null && !e.skipped && (!e.existed || e.beforeHash != null);
    }

    static int fileEntryCount(Snapshot s) {
        return s == null || s.fileEntries == null ? 0 : s.fileEntries.size();
    }

    /** Keep each run's first before-image independent of the rolling pre-tool history. */
    void retainRunBaselines(List<Snapshot> idx) {
        for (Snapshot start : idx) {
            if (!"run_start".equals(start.kind) || start.runId == null || start.runId.isBlank()) continue;
            if (start.runBaselineComplete == null) {
                // Old indexes inferred the baseline from tool snapshots. A sequence gap means
                // an earlier before-image may already have been deleted; never infer through it.
                long lastRunSeq = idx.stream().filter(s -> Objects.equals(start.runId, s.runId))
                    .mapToLong(s -> s.seq).max().orElse(start.seq);
                long expected = start.seq;
                start.runBaselineComplete = true;
                for (Snapshot s : idx) {
                    if (s.seq <= start.seq || s.seq > lastRunSeq) continue;
                    if (s.seq != ++expected) start.runBaselineComplete = false;
                }
                if (!start.runBaselineComplete) addWarning(start, "run_baseline_missing");
            }
            Map<String, FileSnapshotEntry> firstByPath = new LinkedHashMap<>();
            for (FileSnapshotEntry e : start.fileEntries == null ? List.<FileSnapshotEntry>of() : start.fileEntries) {
                firstByPath.put(snapshotPathKey(e), e);
            }
            if (start.warnings == null) start.warnings = new ArrayList<>();
            for (Snapshot s : idx) {
                if (s.seq <= start.seq || !Objects.equals(start.runId, s.runId)
                    || !"pre_tool".equals(s.kind)) continue;
                if (s.warnings != null) {
                    for (String warning : s.warnings) {
                        if (!start.warnings.contains(warning)) addWarning(start, warning);
                    }
                }
                if ("partial".equals(s.fileCoverage)) start.fileCoverage = "partial";
                for (FileSnapshotEntry e : s.fileEntries == null ? List.<FileSnapshotEntry>of() : s.fileEntries) {
                    if (e.path == null) continue;
                    firstByPath.computeIfAbsent(snapshotPathKey(e),
                        key -> M.convertValue(e, FileSnapshotEntry.class));
                }
            }
            start.fileEntries = new ArrayList<>(firstByPath.values());
            if (!start.runBaselineComplete) {
                for (FileSnapshotEntry e : start.fileEntries) {
                    e.skipped = true;
                    e.skippedReason = "run_baseline_missing";
                    markSkippedSummary(e);
                }
            }
            start.fileCoverage = runStartCoverageFor(idx, start, start.fileEntries);
            start.fileRestorable = start.fileEntries.stream().anyMatch(SnapshotStore::isCaptureUsable);
        }
    }

    String runStartCoverageFor(List<Snapshot> idx, Snapshot target, List<FileSnapshotEntry> entries) {
        String base = coverageFor(entries, false);
        if (!"verified".equals(base)) {
            return base;
        }
        for (Snapshot s : idx == null ? List.<Snapshot>of() : idx) {
            if (s.seq < target.seq || !Objects.equals(target.runId, s.runId)) {
                continue;
            }
            if ("partial".equals(s.fileCoverage)) {
                return "partial";
            }
            if (s.warnings != null && s.warnings.stream().anyMatch(w -> w != null
                && (w.contains("bash_partial") || w.contains("git_diff_timeout") || w.contains("git_status_timeout")))) {
                return "partial";
            }
        }
        return base;
    }

    List<FileSnapshotEntry> filterEntries(List<FileSnapshotEntry> entries, Set<String> pathFilter) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<FileSnapshotEntry> out = new ArrayList<>();
        for (FileSnapshotEntry e : entries) {
            if (e.path != null && (pathFilter == null || pathFilter.contains(e.path))) {
                out.add(e);
            }
        }
        return out;
    }

    static String coverageFor(List<FileSnapshotEntry> entries, boolean aborted) {
        int ok = 0;
        int skipped = 0;
        for (FileSnapshotEntry e : entries == null ? List.<FileSnapshotEntry>of() : entries) {
            if (e.skipped || (e.existed && e.beforeHash == null)) {
                skipped++;
            } else {
                ok++;
            }
        }
        if (aborted || (ok > 0 && skipped > 0)) {
            return "partial";
        }
        if (ok > 0) {
            return "verified";
        }
        return "unverified";
    }

    Path verifyFileBlob(Path threadDir, String hash) throws IOException {
        if (hash == null || hash.isBlank()) {
            throw new IOException("missing beforeHash");
        }
        Path blob = threadDir.resolve("blobs").resolve("files").resolve(hash + ".blob");
        if (!Files.isRegularFile(blob)) {
            throw new IOException("missing file blob");
        }
        String actual = sha256(blob);
        if (!Objects.equals(actual, hash)) {
            throw new IOException("file blob hash mismatch");
        }
        return blob;
    }

    public ConversationPayload readConversationPayload(Path threadDir, String hash) throws IOException {
        return readJsonBlob(threadDir, "conversations", hash, ConversationPayload.class);
    }

    public <T> T readJsonBlob(Path threadDir, String subdir, String hash, Class<T> type) throws IOException {
        Path p = threadDir.resolve("blobs").resolve(subdir).resolve(hash + ".json");
        byte[] bytes = Files.readAllBytes(p);
        String actual = sha256(bytes);
        if (!Objects.equals(actual, hash)) {
            throw new IOException("blob hash mismatch");
        }
        return M.readValue(bytes, type);
    }

    public <T> T readJsonBlob(Path threadDir, String subdir, String hash, TypeReference<T> type) throws IOException {
        Path p = threadDir.resolve("blobs").resolve(subdir).resolve(hash + ".json");
        byte[] bytes = Files.readAllBytes(p);
        String actual = sha256(bytes);
        if (!Objects.equals(actual, hash)) {
            throw new IOException("blob hash mismatch");
        }
        return M.readValue(bytes, type);
    }

    public String writeJsonBlob(Path threadDir, String subdir, Object value) throws IOException {
        Path dir = threadDir.resolve("blobs").resolve(subdir);
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "blob-", ".json.tmp");
        MessageDigest md = newSha256Digest();
        boolean promoted = false;
        try (OutputStream raw = Files.newOutputStream(tmp); DigestOutputStream out = new DigestOutputStream(raw, md)) {
            M.writeValue(out, value);
        }
        String hash = hex(md.digest());
        Path dest = dir.resolve(hash + ".json");
        try {
            if (Files.exists(dest)) {
                Files.deleteIfExists(tmp);
            } else {
                try {
                    Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, dest);
                }
                promoted = true;
            }
        } finally {
            if (!promoted) {
                Files.deleteIfExists(tmp);
            }
        }
        return hash;
    }

    void writeFileBlob(Path threadDir, String hash, byte[] bytes) throws IOException {
        writeBlob(threadDir.resolve("blobs").resolve("files").resolve(hash + ".blob"), bytes);
    }

    public void writeBlob(Path path, byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        if (Files.exists(path)) {
            return;
        }
        Path tmp = Files.createTempFile(path.getParent(), path.getFileName().toString() + ".", ".tmp");
        boolean promoted = false;
        try {
            Files.write(tmp, bytes);
            if (!Files.exists(path)) {
                try {
                    Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE);
                    promoted = true;
                } catch (AtomicMoveNotSupportedException e) {
                    try {
                        Files.move(tmp, path);
                        promoted = true;
                    } catch (FileAlreadyExistsException ignored) {
                        // Another writer won the same content-addressed blob race.
                    }
                } catch (FileAlreadyExistsException ignored) {
                    // Another writer won the same content-addressed blob race.
                }
            }
        } finally {
            if (!promoted) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    Path ensureThreadDir(String threadId) throws IOException {
        Path p = snapshotsRoot.resolve(threadId);
        Files.createDirectories(p.resolve("blobs").resolve("files"));
        Files.createDirectories(p.resolve("blobs").resolve("conversations"));
        return p;
    }

    List<Snapshot> readIndex(Path threadDir) {
        Path idx = threadDir.resolve("index.json");
        if (!Files.isRegularFile(idx)) {
            return new ArrayList<>();
        }
        try {
            List<Snapshot> snapshots = new ArrayList<>(M.readValue(Files.readAllBytes(idx), SNAPSHOT_LIST));
            retainRunBaselines(snapshots);
            return snapshots;
        } catch (Exception e) {
            log.warn("snapshot index unreadable {}: {}", idx, e.getMessage());
            throw new SnapshotIndexException(idx, e);
        }
    }

    void writeIndex(Path threadDir, List<Snapshot> idx) throws IOException {
        retainRunBaselines(idx);
        Files.createDirectories(threadDir);
        Path p = threadDir.resolve("index.json");
        Path tmp = threadDir.resolve("index.json.tmp");
        Files.write(tmp, M.writeValueAsBytes(idx));
        try {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    Snapshot findBySeq(Path threadDir, long seq) {
        return findBySeq(readIndex(threadDir), seq);
    }

    static Snapshot findBySeq(List<Snapshot> idx, long seq) {
        for (Snapshot s : idx == null ? List.<Snapshot>of() : idx) {
            if (s.seq == seq) {
                return s;
            }
        }
        return null;
    }

    FileSnapshotEntry findFileEntry(Snapshot s, String scope, String path) {
        for (FileSnapshotEntry e : s.fileEntries == null ? List.<FileSnapshotEntry>of() : s.fileEntries) {
            if (Objects.equals(scopeOf(e), normalizeScope(scope)) && Objects.equals(e.path, path)) {
                return e;
            }
        }
        return null;
    }

    Map<String, KnownFileState> knownAfterStates(List<Snapshot> idx, Snapshot target) {
        Map<String, KnownFileState> out = new HashMap<>();
        for (Snapshot s : idx == null ? List.<Snapshot>of() : idx) {
            if (s.seq <= target.seq) {
                continue;
            }
            if ("run_start".equals(target.kind) && !Objects.equals(target.runId, s.runId)) {
                continue;
            }
            if ("pre_restore".equals(s.kind) || "manual".equals(s.kind) || "branch".equals(s.kind)) {
                continue;
            }
            for (FileSnapshotEntry e : s.fileEntries == null ? List.<FileSnapshotEntry>of() : s.fileEntries) {
                if (e.path == null) {
                    continue;
                }
                KnownFileState state = out.computeIfAbsent(snapshotPathKey(e), k -> new KnownFileState());
                if (e.afterHash != null) {
                    state.hashes.add(e.afterHash);
                }
                if (Boolean.FALSE.equals(e.afterExisted)) {
                    state.deleted = true;
                }
            }
        }
        return out;
    }

    static String scopeOf(FileSnapshotEntry e) {
        return normalizeScope(e == null ? null : e.scope);
    }

    static String normalizeScope(String scope) {
        return SCOPE_OUTSIDE.equals(scope) ? SCOPE_OUTSIDE : SCOPE_WORKSPACE;
    }

    static String snapshotPathKey(FileSnapshotEntry e) {
        return scopeOf(e) + "\n" + e.path;
    }

    static void markSkippedSummary(FileSnapshotEntry e) {
        if (e != null) {
            e.changeType = "skipped";
        }
    }

    static void copyDiffSummary(FileSnapshotEntry e, RestoreFilePlan fp) {
        if (e == null || fp == null) {
            return;
        }
        fp.changeType = e.changeType;
        fp.linesAdded = e.linesAdded;
        fp.linesDeleted = e.linesDeleted;
        fp.diffAvailable = e.diffAvailable;
        fp.diffBinary = e.diffBinary;
        fp.diffWhitespaceOnly = e.diffWhitespaceOnly;
        fp.diffTruncated = e.diffTruncated;
    }

    public static String sha256(Path path) throws IOException {
        MessageDigest md = newSha256Digest();
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return hex(md.digest());
    }

    public static String sha256(byte[] bytes) {
        MessageDigest md = newSha256Digest();
        return hex(md.digest(bytes));
    }

    static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] dig) {
        StringBuilder sb = new StringBuilder(dig.length * 2);
        for (byte b : dig) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public static List<String> sanitizeSnapshotStrings(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : values) {
            String s = value == null ? "" : value.replaceAll("\\s+", " ").trim();
            if (!s.isBlank()) {
                out.add(s.length() > 180 ? s.substring(0, 177).trim() + "..." : s);
            }
        }
        return List.copyOf(out);
    }

    void addWarning(String threadId, long seq, String warning) {
        if (!Ids.isSafe(threadId)) {
            return;
        }
        synchronized (lockFor(threadId)) {
            try {
                Path threadDir = ensureThreadDir(threadId);
                List<Snapshot> idx = readIndex(threadDir);
                Snapshot s = findBySeq(idx, seq);
                if (s != null) {
                    addWarning(s, warning);
                    writeIndex(threadDir, idx);
                }
            } catch (Exception ignored) {
            }
        }
    }

    static void addWarning(Snapshot s, String warning) {
        if (warning == null || warning.isBlank()) {
            return;
        }
        if (s.warnings == null) {
            s.warnings = new ArrayList<>();
        }
        s.warnings.add(warning);
    }

    void pruneThread(List<Snapshot> idx, Path threadDir) throws IOException {
        int max = snapCfg.getMaxSnapshotsPerThread() > 0 ? snapCfg.getMaxSnapshotsPerThread() : MAX_SNAPSHOTS_PER_THREAD;
        if (idx.size() <= max) {
            return;
        }
        while (idx.size() > max) {
            int removeAt = firstPrunableSnapshotIndex(idx, runIdsWithRemainingToolSnapshots(idx));
            if (removeAt < 0) {
                break;
            }
            idx.remove(removeAt);
        }
        writeIndex(threadDir, idx);
        gcBlobs(threadDir, idx);
    }

    static Set<String> runIdsWithRemainingToolSnapshots(List<Snapshot> idx) {
        Set<String> out = new HashSet<>();
        for (Snapshot s : idx == null ? List.<Snapshot>of() : idx) {
            if ("pre_tool".equals(s.kind) && s.runId != null && !s.runId.isBlank()) {
                out.add(s.runId);
            }
        }
        return out;
    }

    static int firstPrunableSnapshotIndex(List<Snapshot> idx, Set<String> protectedRunIds) {
        for (int i = 0; i < (idx == null ? 0 : idx.size()); i++) {
            if (!isProtectedRunStart(idx.get(i), protectedRunIds)) {
                return i;
            }
        }
        return -1;
    }

    static boolean isProtectedRunStart(Snapshot s, Set<String> protectedRunIds) {
        return s != null && "run_start".equals(s.kind) && s.runId != null && protectedRunIds != null
            && protectedRunIds.contains(s.runId);
    }

    void gcBlobs(Path threadDir, List<Snapshot> idx) {
        long startedAt = System.currentTimeMillis();
        Set<String> live = new HashSet<>();
        for (Snapshot s : idx) {
            if (s.conversationHash != null) {
                addLive(live, s.conversationHash);
                try {
                    ConversationPayload p = readConversationPayload(threadDir, s.conversationHash);
                    addLive(live, p.messagesHash);
                    addLive(live, p.stateHash);
                    addLive(live, p.todosHash);
                } catch (Exception e) {
                    log.warn("snapshot blob GC skipped for {} because conversation manifest {} is unreadable: {}",
                        threadDir.getFileName(), s.conversationHash, e.getMessage());
                    return;
                }
            }
            for (FileSnapshotEntry e : s.fileEntries == null ? List.<FileSnapshotEntry>of() : s.fileEntries) {
                if (e.beforeHash != null) {
                    addLive(live, e.beforeHash);
                }
            }
        }
        try (Stream<Path> all = Files.walk(threadDir.resolve("blobs"))) {
            all.filter(Files::isRegularFile).forEach(p -> {
                String name = p.getFileName().toString();
                int dot = name.indexOf('.');
                String hash = dot > 0 ? name.substring(0, dot) : name;
                if (!live.contains(hash) && isGcEligible(p, startedAt)) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    static void addLive(Set<String> live, String hash) {
        if (hash != null && !hash.isBlank()) {
            live.add(hash);
        }
    }

    static boolean isGcEligible(Path blob, long gcStartedAt) {
        try {
            long modifiedAt = Files.getLastModifiedTime(blob).toMillis();
            return modifiedAt < gcStartedAt - GC_NEW_BLOB_GRACE_MS;
        } catch (IOException e) {
            return false;
        }
    }

    void enforceGlobalDiskBudget() {
        long budget = snapCfg.getTotalDiskBudgetBytes();
        if (budget <= 0 || !Files.isDirectory(snapshotsRoot)) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = lastDiskBudgetCheckMs;
        if (last > 0 && now - last < DISK_BUDGET_CHECK_INTERVAL_MS) {
            return;
        }
        lastDiskBudgetCheckMs = now;
        try {
            long total;
            try (Stream<Path> s = Files.walk(snapshotsRoot)) {
                total = s.filter(Files::isRegularFile).mapToLong(p -> {
                    try {
                        return Files.size(p);
                    } catch (IOException e) {
                        return 0L;
                    }
                }).sum();
            }
            if (total <= budget) {
                return;
            }
            List<SnapshotRef> refs = new ArrayList<>();
            try (Stream<Path> threads = Files.list(snapshotsRoot)) {
                for (Path td : (Iterable<Path>)threads::iterator) {
                    if (!Files.isDirectory(td)) {
                        continue;
                    }
                    try {
                        for (Snapshot s : readIndex(td)) {
                            refs.add(new SnapshotRef(td.getFileName().toString(), s.seq,
                                s.takenAt == null ? "" : s.takenAt));
                        }
                    } catch (SnapshotIndexException e) {
                        log.warn("snapshot disk-budget enforcement skipped unreadable index under {}",
                            td.getFileName());
                    }
                }
            }
            refs.sort(Comparator.comparing((SnapshotRef r) -> r.takenAt).thenComparingLong(r -> r.seq));
            for (SnapshotRef r : refs) {
                if (total <= budget) {
                    break;
                }
                total -= pruneOneSnapshot(r.threadId, r.seq, true);
            }
        } catch (Exception e) {
            log.warn("snapshot disk-budget enforcement failed: {}", e.getMessage());
        }
    }

    long pruneOneSnapshot(String threadId, long seq) {
        return pruneOneSnapshot(threadId, seq, false);
    }

    long pruneOneSnapshot(String threadId, long seq, boolean protectRunStart) {
        if (!Ids.isSafe(threadId) || seq <= 0) {
            return 0L;
        }
        synchronized (lockFor(threadId)) {
            try {
                Path threadDir = snapshotsRoot.resolve(threadId);
                List<Snapshot> idx = readIndex(threadDir);
                if (protectRunStart) {
                    Snapshot target = findBySeq(idx, seq);
                    if (isProtectedRunStart(target, runIdsWithRemainingToolSnapshots(idx))) {
                        return 0L;
                    }
                }
                boolean removed = idx.removeIf(s -> s.seq == seq);
                if (!removed) {
                    return 0L;
                }
                long before = dirSize(threadDir.resolve("blobs"));
                writeIndex(threadDir, idx);
                gcBlobs(threadDir, idx);
                long freed = Math.max(0L, before - dirSize(threadDir.resolve("blobs")));
                return freed > 0L ? freed : 1L;
            } catch (Exception e) {
                return 0L;
            }
        }
    }

    static long dirSize(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        }
    }
    public record SnapshotRef(String threadId, long seq, String takenAt) {
    }
    public static class SnapshotIndexException extends RuntimeException {
        public SnapshotIndexException(Path path, Throwable cause) {
            super("snapshot index unreadable: " + path, cause);
        }
    }
    static final class KnownFileState {
        static final KnownFileState EMPTY = new KnownFileState();

        final Set<String> hashes = new HashSet<>();
        boolean deleted;
    }
}
