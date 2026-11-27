package com.harnex.application.run;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Locale;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import com.harnex.config.AgentConfig;
import com.harnex.config.ProjectRuntime;
import com.harnex.contract.run.RunCreateRequest;
import com.harnex.conversation.ConversationRepository;
import com.harnex.core.AgentExecutionMapper;
import com.harnex.core.AgentExecutionOptions;
import com.harnex.core.PermissionContext;
import com.harnex.core.StepLimits;
import com.harnex.execution.PlanReviewPolicy;
import com.harnex.execution.ScopeIdentity;
import com.harnex.execution.TextTarget;
import com.harnex.model.StreamEvent;
import com.harnex.run.*;
import com.harnex.session.SessionStore;
import com.harnex.util.JsonFingerprint;

/** Gateway ingress joins the same durable admission, executor, archive and terminal lifecycle as Web/CLI. */
@Service
@ProjectRuntime
public final class GatewayRunService {
    private final RunRequestService requests;
    private final RunCoordinator runs;
    private final SessionStore sessions;
    private final ConversationRepository archive;
    private final ScopeIdentity scope;
    private final AgentConfig config;

    public GatewayRunService(RunRequestService requests, RunCoordinator runs, SessionStore sessions,
        ConversationRepository archive, ScopeIdentity scope, AgentConfig config) {
        this.requests = requests; this.runs = runs; this.sessions = sessions;
        this.archive = archive; this.scope = scope; this.config = config;
    }

    public record Command(String conversationId, String binding, String channel, String user, String requestId,
        String input, AgentExecutionOptions options, TextTarget target, String permissionMode) {}

    public RunRequestService.CreateResult submit(Command command) { return submit(command, null); }

    public RunRequestService.CreateResult submit(Command command, Consumer<RunHandle> beforeDispatch) {
        var origin = new RunOrigin(RunOrigin.Kind.GATEWAY, command.binding());
        // A platform event identifies the original input. Sticky model/mode settings and the selected
        // conversation branch may change after acceptance; redelivery must still return the original Run.
        String fingerprint = JsonFingerprint.sha256(Map.of("channel", Objects.toString(command.channel(), ""),
            "user", Objects.toString(command.user(), ""), "input", command.input()));
        var replay = requests.replayIngress(command.requestId(), fingerprint, origin);
        if (replay != null) {
            if (replay.run() != null && beforeDispatch != null) beforeDispatch.accept(replay.run());
            return replay;
        }

        var thread = sessions.get(command.conversationId()).orElse(null);
        var defaults = channelDefaults(command.channel());
        List<String> toolsets = thread == null ? defaults == null ? List.of() : defaults.getToolsets() : thread.getToolsets();
        TextTarget target = command.target();
        if (target == null && thread != null) target = new TextTarget(thread.getProvider(), thread.getModel(), thread.getReasoningEffort());
        if (target == null && defaults != null && defaults.getModel() != null && !defaults.getModel().isBlank()) {
            target = new TextTarget(null, defaults.getModel(), null);
        }
        String mode = command.permissionMode();
        if (mode == null && thread != null && thread.getState() != null) mode = thread.getState().getPermissionMode();
        AgentExecutionOptions options = command.options() == null
            ? new AgentExecutionOptions(PermissionContext.READ_ONLY, StepLimits.resolve(config, null, config.getMaxIterations()), null, PlanReviewPolicy.AUTOMATIC)
            : command.options();
        var request = new RunCreateRequest();
        request.setConversationId(command.conversationId()); request.setClientRequestId(command.requestId());
        request.setInput(command.input()); request.setChannel(command.channel());
        request.setExecution(AgentExecutionMapper.spec(options, target, toolsets, mode));
        return requests.createIngress(request, origin, fingerprint, beforeDispatch);
    }

    private AgentConfig.ChannelDefault channelDefaults(String channel) {
        var defaults = config.getGateway().getChannelDefaults();
        return defaults == null ? null : defaults.get(Objects.toString(channel, "").trim().toLowerCase(Locale.ROOT));
    }

    public void onConversationDeleted(Consumer<String> listener) { sessions.onThreadDeleted(listener); }
    public boolean cancel(String runId) { return runs.cancel(runId); }

    /** Archived public output is the result authority, including replay after a Runtime restart. */
    public String reply(RunHandle run) {
        if (run.getStatus() == RunStatus.CANCELLED || run.isCancelRequested()) return "[agent cancelled]";
        String output = "";
        var reference = run.getSubmission();
        if (reference != null) {
            var turn = archive.findTurn(scope.scopeId(), run.getThreadId(), reference.turnId()).orElse(null);
            var message = turn == null ? null : archive.findMessage(scope.scopeId(), run.getThreadId(), turn.activeAttemptId()).orElse(null);
            if (message != null) output = message.plainText();
        }
        String detail = run.getError();
        if (run.getStatus() == RunStatus.INCOMPLETE) {
            String status = detail == null || detail.isBlank() ? "任务尚未完成。" : "任务尚未完成：" + detail;
            // Keep the outcome visible even when a channel caps a long partial answer.
            return output.isBlank() ? status : status + "\n\n" + output;
        }
        if (!output.isBlank()) return output;
        return "[agent error] " + (detail == null || detail.toString().isBlank() ? "no reply produced" : detail);
    }

    public RunEventBus.Subscription observe(RunHandle run, Consumer<StreamEvent> events, Runnable completed) {
        var completion = requests.completion(run);
        RunEventBus.Subscription subscription = run.isTerminal() ? () -> {} : runs.eventBus().subscribe(run, 0, new RunEventBus.Listener() {
            @Override public void onEvent(StreamEvent event) {
                if (events != null) events.accept(event);
            }
            @Override public void onComplete() {}
        });
        // A done event precedes the worker's finally block. Release channel permits/reply only after
        // the shared execution lease has actually closed, so an immediate follow-up can be admitted.
        completion.whenComplete((finished, failure) -> completed.run());
        return subscription;
    }
}
