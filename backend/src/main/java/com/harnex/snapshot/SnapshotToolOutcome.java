package com.harnex.snapshot;
/** Only coverage facts cross the tool/snapshot boundary. */
public interface SnapshotToolOutcome {
    String getToolName();
    boolean isError();
}
