package com.harnex.web.api.run;

import com.harnex.contract.goal.GoalApiRequests;
import com.harnex.run.RunControls;

/** Transport DTOs stop here; internal callers use the same commands without depending on the HTTP contract. */
public final class RunControlMapper {
    private RunControlMapper() {}

    public static RunControls.Control command(GoalApiRequests.Control request) {
        return request == null ? null : new RunControls.Control(request.revision(), request.clientRequestId(), request.interactionTarget());
    }

    public static RunControls.Review command(GoalApiRequests.Review request) {
        return request == null ? null : new RunControls.Review(request.revision(), request.decision(), request.feedback(), request.clientRequestId());
    }
}
