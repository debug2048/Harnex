package com.harnex.application.run;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import com.harnex.execution.ExecutionSpec;
import com.harnex.run.*;
import com.harnex.util.Ids;
/** Chooses ordinary versus resumable controls at the application boundary, independently of HTTP. */
@Service
public final class RunCommands {
    private final RunCoordinator runs;
    private final List<RunControls> controls;
    public RunCommands(RunCoordinator runs, List<RunControls> controls) { this.runs = runs; this.controls = List.copyOf(controls); }
    public record Cancellation(Map<String,Object> direct, RunControls.ControlResult controlled) {}
    public Cancellation cancel(String id, RunControls.Control request) {
        if (!Ids.isSafeCallId(id)) return rejected("bad_request", "invalid runId");
        var run = runs.get(id);
        if (run == null) return rejected("run_not_found", "no such run (unknown or expired)");
        if (run.getGoalId() != null && request != null) {
            if (controls.isEmpty()) return rejected("workspace_required", "This execution requires its project Runtime");
            return new Cancellation(null, controls.get(0).cancel(id, request));
        }
        boolean cancelled = runs.cancel(id);
        return new Cancellation(Map.of("cancelled", cancelled, "status", run.getStatus().name()), null);
    }
    private static Cancellation rejected(String code, String message) { return new Cancellation(null, RunControls.ControlResult.rejected(code,message)); }
    public RunControls.ControlResult pause(String id, RunControls.Control request) { return agent(id, control -> control.pause(id, request)); }
    public RunControls.ControlResult resume(String id, RunControls.Control request) { return agent(id, control -> control.resume(id, request)); }
    public RunControls.ControlResult review(String id, RunControls.Review request) { return agent(id, control -> control.review(id, request)); }
    private RunControls.ControlResult agent(String id, Function<RunControls,RunControls.ControlResult> action) {
        var run = runs.get(id);
        if (run != null && run.getExecutionSpec().kind() != ExecutionSpec.Kind.AGENT) return RunControls.ControlResult.rejected(
            "unsupported_control", "This control is only available for Agent executions");
        return controls.isEmpty() ? RunControls.ControlResult.rejected("workspace_required", "This execution requires its project Runtime")
            : action.apply(controls.get(0));
    }
}
