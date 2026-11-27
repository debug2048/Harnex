package com.harnex.application.snapshot;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import com.harnex.config.ProjectRuntime;
import com.harnex.process.ChildProcessEnvironment;
import com.harnex.snapshot.SnapshotWorkspace;
import com.harnex.workspace.WorkspacePathResolver;
import lombok.extern.slf4j.Slf4j;
/** Workspace policy and host process access stay with the workspace adapter, outside snapshot storage. */
@Component @ProjectRuntime @Slf4j
public final class WorkspaceSnapshotAdapter implements SnapshotWorkspace {
    private final WorkspacePathResolver paths;
    private final com.harnex.config.AgentConfig.Snapshot snapCfg;
    public WorkspaceSnapshotAdapter(WorkspacePathResolver paths, com.harnex.config.AgentConfig config) { this.paths = paths; this.snapCfg = config.getSnapshot(); }
    @Override public Path getProjectRoot() { return paths.getProjectRoot(); }
    @Override public Path workspaceFor(String id) { return paths.workspaceFor(id); }
    @Override public Zone classify(Path path, String id) {
        var zone = paths.classify(path, id); return zone == null ? null : Zone.valueOf(zone.name());
    }
    @Override public Boolean checkGitIgnore(Path root, String rel) {
        if (rel == null || rel.isBlank() || !Files.exists(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Process p = null;
        try {
            p = ChildProcessEnvironment.start(
                new ProcessBuilder("git", "check-ignore", "-q", "--", rel)
                    .directory(root.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD));
            long timeout = snapCfg.getGitTimeoutMs() > 0 ? snapCfg.getGitTimeoutMs() : 2_000L;
            if (!p.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return null;
            }
            int code = p.exitValue();
            if (code == 0) {
                return true;
            }
            if (code == 1) {
                return false;
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }
}
