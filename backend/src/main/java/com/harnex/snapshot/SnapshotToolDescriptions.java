package com.harnex.snapshot;
import java.util.List;
import com.harnex.model.ToolCall;
/** Display projection supplied by the domain that understands tool calls. */
public interface SnapshotToolDescriptions { List<String> summaries(List<ToolCall> calls); }
