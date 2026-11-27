package com.harnex.web.api.mcp;
import com.harnex.application.tool.McpToolCalls;

import java.util.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.harnex.config.ProjectRuntime;
import com.harnex.tool.*;

import lombok.extern.slf4j.Slf4j;

/**
 * Expose Harnex's built-in tools as a Model Context Protocol server so external agents (Claude Desktop
 * / Cursor / VS Code Continue / another Harnex instance) can call them over JSON-RPC.
 *
 * <p>
 * Two endpoints:
 *
 * <ul>
 * <li>{@code GET  /api/mcp/server/info} — capability discovery (also useful for healthchecks)</li>
 * <li>{@code POST /api/mcp/server/rpc} — JSON-RPC 2.0 entrypoint, supports {@code tools/list} and
 * {@code tools/call}</li>
 * </ul>
 *
 * <p>
 * The RPC endpoint returns one JSON response per call.
 *
 * <p>
 * <b>Security:</b>
 * <ul>
 * <li>Disabled by default — set {@code harnex.mcp.server-enabled=true} (and {@code HARNEX_MCP_SERVER_ENABLED=true}) to
 * expose. Reasoning: the moment this is on, any holder of a valid {@code HARNEX_AUTH_TOKENS} bearer can drive
 * {@code bash}, {@code file_write}, etc. on this host. Operators must opt in deliberately.</li>
 * <li>Reuses the standard {@code ApiAuthFilter} bearer / cookie auth — same gate as the chat endpoints. Unauthenticated
 * calls 401 before reaching this controller.</li>
 * <li>Tool exposure is filtered through {@link com.harnex.config.AgentConfig.Toolsets} — by default we expose the
 * {@code read} preset (no bash / no writes). Operators wanting to expose write capability set
 * {@code harnex.mcp.server-toolset=act} (or any custom preset name).</li>
 * <li>Each call runs in a synthetic ephemeral {@link ConversationThread} — no persistence, no audit log of the caller's
 * turn. The tool's own audit hooks still fire.</li>
 * </ul>
 *
 * <p>
 * Resources, prompts and roots are not supported.
 */
@Slf4j
@RestController
@ProjectRuntime
@RequestMapping("/api/mcp/server")
public class McpServerController {

    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "harnex";
    private final McpToolCalls commands;
    private final boolean enabled;
    public McpServerController(McpToolCalls commands, @Value("${harnex.mcp.server-enabled:false}") boolean enabled) {
        this.commands=commands;this.enabled=enabled;
        if(enabled) log.info("McpServerController enabled — exposing toolset '{}' under /api/mcp/server/rpc (permission-mode={})",
            commands.preset(),commands.permissionMode());
    }

    @GetMapping(path = "/info", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> info() {
        if (!enabled)
            return disabledResponse();
        return ResponseEntity.ok(Map.of("name", SERVER_NAME, "protocolVersion", PROTOCOL_VERSION, "capabilities",
            Map.of("tools", Map.of()), "exposedToolset", commands.preset(), "exposedToolCount", commands.exposedTools().size()));
    }

    @PostMapping(path = "/rpc", consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> rpc(@RequestBody Map<String, Object> body) {
        if (!enabled)
            return disabledResponse();
        Object id = body.get("id");
        String method = String.valueOf(body.getOrDefault("method", ""));
        @SuppressWarnings("unchecked")
        Map<String, Object> params = body.get("params") instanceof Map<?, ?> p ? (Map<String, Object>)p : Map.of();
        try {
            switch (method) {
                case "initialize" -> {
                    return ResponseEntity
                        .ok(jsonRpcResult(id, Map.of("protocolVersion", PROTOCOL_VERSION, "capabilities",
                            Map.of("tools", Map.of()), "serverInfo", Map.of("name", SERVER_NAME, "version", "1.0"))));
                }
                case "tools/list" -> {
                    List<Map<String, Object>> tools = new ArrayList<>();
                    for (Tool t : commands.list()) {
                        ToolDefinition d = t.getDefinition();
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", d.getName() == null ? t.getName() : d.getName());
                        entry.put("description", d.getDescription() == null ? t.getDescription() : d.getDescription());
                        entry.put("inputSchema", d.getParameters() == null
                            ? Map.of("type", "object", "properties", Map.of()) : d.getParameters());
                        tools.add(entry);
                    }
                    return ResponseEntity.ok(jsonRpcResult(id, Map.of("tools", tools)));
                }
                case "tools/call" -> {
                    String name=String.valueOf(params.getOrDefault("name",""));
                    @SuppressWarnings("unchecked") Map<String,Object> args=params.get("arguments") instanceof Map<?,?> value?(Map<String,Object>)value:Map.of();
                    try {
                        var result=commands.invoke(name,args);
                        return ResponseEntity.ok(jsonRpcResult(id,Map.of("content",List.of(Map.of("type","text","text",result.text())),
                            "isError",result.error(),"durationMs",result.durationMs())));
                    } catch(McpToolCalls.InvalidCall invalid) {
                        return ResponseEntity.ok(jsonRpcError(id,invalid.invalidArguments()?-32602:-32601,invalid.getMessage()));
                    }
                }
                case "ping" -> {
                    return ResponseEntity.ok(jsonRpcResult(id, Map.of()));
                }
                default -> {
                    return ResponseEntity.ok(jsonRpcError(id, -32601, "Method not implemented: " + method));
                }
            }
        } catch (RuntimeException e) {
            log.warn("MCP server RPC '{}' failed: {}", method, e.getMessage());
            return ResponseEntity.ok(jsonRpcError(id, -32603, "Internal error: " + e.getMessage()));
        }
    }



    private static Map<String, Object> jsonRpcResult(Object id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> jsonRpcError(Object id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }

    private static ResponseEntity<?> disabledResponse() {
        return ResponseEntity.status(404)
            .body(Map.of("error", "MCP server mode disabled. Set harnex.mcp.server-enabled=true to enable."));
    }
}
