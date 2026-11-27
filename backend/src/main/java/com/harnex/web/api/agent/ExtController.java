package com.harnex.web.api.agent;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.harnex.config.ProjectRuntime;
import com.harnex.moa.MixtureOfAgentsService;
import com.harnex.application.agent.ExternalAgentCommands;
import com.harnex.subagent.SubAgentExecutor.DelegateRequest;
import com.harnex.subagent.SubAgentExecutor.SubAgentResult;

@RestController
@ProjectRuntime
@RequestMapping("/api")
public class ExtController {

    private final ExternalAgentCommands commands;
    public ExtController(ExternalAgentCommands commands) { this.commands = commands; }

    @PostMapping("/moa")
    public ResponseEntity<?> moa(@RequestBody Map<String, String> body) {
        try {
            return ResponseEntity.ok(commands.moa(body.getOrDefault("prompt", "")));
        } catch (MixtureOfAgentsService.MoaBusyException busy) {
            // Structured back-pressure: 503 + Retry-After hint instead of a generic 500. The
            // service refuses overlapping batches by design (see MixtureOfAgentsService.invoke
            // — single-permit batch gate) so a saturated client can implement exponential
            // backoff against this status code rather than treating it as a real outage.
            return ResponseEntity.status(503).header("Retry-After", "5")
                .body(Map.of("error", "moa_busy", "message", busy.getMessage()));
        } catch (IllegalStateException cfgErr) {
            // Configuration / disabled: 400 makes the misconfiguration explicit instead of 500.
            return ResponseEntity.badRequest().body(Map.of("error", "moa_unavailable", "message", cfgErr.getMessage()));
        }
    }

    @PostMapping("/delegate")
    public SubAgentResult delegate(@RequestBody DelegateRequest req) {
        return commands.delegate(req);
    }

}
