package com.harnex.application.tool;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.harnex.application.session.SessionHooks;
import com.harnex.config.ProjectRuntime;
import com.harnex.core.AgentCtx;
import com.harnex.mcp.McpRegistry;
import com.harnex.middleware.SensitiveDataMiddleware;
import com.harnex.model.ConversationThread;
import com.harnex.model.ToolCall;
import com.harnex.observability.HarnexMetrics;
import com.harnex.tool.*;
import com.harnex.tool.approval.ApprovalService;
import com.harnex.toolset.ToolsetRegistry;
import lombok.extern.slf4j.Slf4j;
/** Non-interactive tool use case: exposure, approval, middleware, redaction and ephemeral-state cleanup are one boundary. */
@Service @ProjectRuntime @Slf4j
public final class McpToolCalls {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ToolRegistry tools;
    private final ToolsetRegistry toolsets;
    private final McpRegistry registry;
    private final ParallelToolExecutor executor;
    private final ApprovalService approvals;
    private final HarnexMetrics metrics;
    private final SensitiveDataMiddleware sensitive;
    private final SessionHooks cleanup;
    private final String preset, permissionMode;
    public McpToolCalls(ToolRegistry tools, ToolsetRegistry toolsets, McpRegistry registry, ParallelToolExecutor executor,
        ApprovalService approvals, HarnexMetrics metrics, SensitiveDataMiddleware sensitive,
        @Autowired(required=false) SessionHooks cleanup,
        @Value("${harnex.mcp.server-toolset:read}") String preset,
        @Value("${harnex.mcp.server-permission-mode:yolo}") String permissionMode) {
        this.tools = tools;
        this.toolsets = toolsets;
        this.registry = registry;
        this.executor = executor;
        this.approvals = approvals;
        this.metrics = metrics;
        this.sensitive = sensitive;
        this.cleanup = cleanup;
        this.preset=preset==null||preset.isBlank()?"read":preset;
        this.permissionMode=permissionMode==null||permissionMode.isBlank()?"yolo":permissionMode.trim().toLowerCase(Locale.ROOT);
    }
    public String preset() { return preset; }
    public String permissionMode() { return permissionMode; }
    public List<Tool> exposedTools() {
        List<Tool> exposed = new ArrayList<>();
        for (String name : toolsets.resolve(List.of(preset))) {
            Tool tool = tools.get(name);
            if (tool != null) exposed.add(tool);
        }
        return exposed;
    }
    public List<Tool> list() { registry.prepareToolsets(List.of(preset));return exposedTools(); }
    public record Invocation(String text, boolean error, long durationMs) {}
    public static final class InvalidCall extends RuntimeException {
        private final boolean invalidArguments;
        public InvalidCall(String message,boolean invalidArguments){super(message);this.invalidArguments=invalidArguments;}
        public boolean invalidArguments(){return invalidArguments;}
    }
    public Invocation invoke(String name,Map<String,Object> arguments) {
        registry.prepareToolsets(List.of(preset));
        Tool tool=tools.get(name);
        if(tool==null) throw new InvalidCall("Unknown tool: "+name,false);
        if(!exposedTools().contains(tool)) throw new InvalidCall("Tool not exposed by this MCP server (configured toolset='"+preset+"')",false);
        ConversationThread thread = new ConversationThread();
        thread.setId("mcp-server-" + UUID.randomUUID());
        try {
            if(thread.getState()!=null) thread.getState().setPermissionMode(permissionMode);
            ToolContext context=new ToolContext(thread,null);
            AgentCtx agent=new AgentCtx(thread,null);
            String json;
            try {
                json = JSON.writeValueAsString(arguments);
            } catch (Exception invalid) {
                throw new InvalidCall("Invalid arguments: " + invalid.getMessage(), true);
            }
            ToolCall call=ToolCall.builder().id("mcp-"+UUID.randomUUID()).name(name).arguments(json).build();
            ApprovalService.Decision decision=approvals.decide(call,context);
            if(decision==ApprovalService.Decision.DENY||decision==ApprovalService.Decision.ASK){
                metrics.approvalBlocks.increment();
                metrics.toolErrors.increment();
                String reason=decision==ApprovalService.Decision.DENY
                    ?Optional.ofNullable(approvals.denialReason(call,context)).filter(value->!value.isBlank()).orElse("Denied by approval policy")
                    :"requires interactive approval which is unavailable on the MCP server endpoint (no UI emitter); permission-mode='"+permissionMode
                        +"' does not auto-allow tool '"+name+"'. Set harnex.mcp.server-permission-mode=yolo (or widen accept-edits) to permit this tool over MCP, or call it through the WebUI/TUI.";
                log.warn("MCP tools/call refused: tool={} decision={} thread={} reason={}",name,decision,thread.getId(),reason);
                return new Invocation(reason,true,0);
            }
            long started=System.currentTimeMillis();
            List<ToolResult> results=executor.executeBatch(List.of(call),context,agent);
            long duration=System.currentTimeMillis()-started;
            ToolResult result=results.isEmpty()?null:results.get(0);
            // The batch middleware runs pre/post tool hooks; this endpoint still owns its final output redaction.
            String text=sensitive.redactToolContent(result==null||result.getContent()==null?"":result.getContent());
            return new Invocation(text,result!=null&&result.isError(),duration);
        } finally {
            if (cleanup != null) try {
                cleanup.purgeEphemeralThread(thread.getId());
            } catch (Exception failure) {
                log.debug("MCP synthetic-thread cleanup failed for {}: {}", thread.getId(), failure.toString());
            }
        }
    }
}
