package com.harnex.snapshot;
import java.nio.file.Path;
/** Workspace boundaries and host Git policy, supplied independently of snapshot persistence. */
public interface SnapshotWorkspace {
    enum Zone { GREEN, YELLOW, RED }
    Path getProjectRoot();
    Path workspaceFor(String threadId);
    Zone classify(Path path, String threadId);
    Boolean checkGitIgnore(Path root, String relativePath);
}
