package com.harnex.run;

import java.util.List;
import com.harnex.conversation.ContentPart;

/** Optional result projection, invoked after the authoritative archive commit and before terminal publication. */
public interface RunResultSink {
    void capture(RunHandle run, List<ContentPart> content, RunStatus status, String detail);
}
