package com.campus.modules.ai.mcp;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.agent.model.ToolExecutionRecord;
import com.campus.modules.ai.agent.tool.AiTool;
import com.campus.modules.ai.agent.tool.AiToolEnum;
import com.campus.modules.ai.agent.tool.ToolRegistry;
import com.campus.modules.ai.config.AiMcpConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 标准 MCP (Model Context Protocol) JSON-RPC 2.0 核心分发服务
 * 严格执行只读公开工具白名单隔离：严禁暴露 query_my_* 个人隐私工具及 prepare_* 写预检工具。
 */
@Slf4j
@Service
public class McpServerService {

    private static final List<String> MCP_READ_ONLY_TOOL_ORDER = List.of(
            AiToolEnum.SEARCH_KNOWLEDGE.getFunctionName(),
            AiToolEnum.SEARCH_OPEN_ACTIVITIES.getFunctionName(),
            AiToolEnum.SEARCH_MALL_GIFTS.getFunctionName());

    private static final Set<String> MCP_READ_ONLY_TOOLS = Set.copyOf(MCP_READ_ONLY_TOOL_ORDER);

    private static final String SERVER_INSTRUCTIONS =
            "EduPoint 校园活动与积分平台只读 MCP Server：仅提供平台规则知识库检索、公开活动查询与积分商城礼品目录查询，不暴露个人隐私数据或写入操作。";

    private final ToolRegistry toolRegistry;
    private final AiMcpConfig mcpConfig;
    private final AiMetricsCollector aiMetricsCollector;

    public McpServerService(ToolRegistry toolRegistry, AiMcpConfig mcpConfig) {
        this(toolRegistry, mcpConfig, null);
    }

    @Autowired
    public McpServerService(
            ToolRegistry toolRegistry,
            AiMcpConfig mcpConfig,
            @Nullable AiMetricsCollector aiMetricsCollector) {
        this.toolRegistry = toolRegistry;
        this.mcpConfig = mcpConfig;
        this.aiMetricsCollector = aiMetricsCollector;
    }

    /**
     * 判断工具是否允许通过对外 MCP Server 暴露（白名单与公开属性双重校验）
     */
    public boolean isAllowedReadOnlyTool(String toolName) {
        return toolName != null
                && MCP_READ_ONLY_TOOLS.contains(toolName)
                && toolRegistry.isPublicTool(toolName);
    }

    /**
     * 获取当前实际对外暴露的 MCP 只读工具名称列表
     */
    public List<String> getExposedToolNames() {
        List<String> names = new ArrayList<>();
        for (String name : MCP_READ_ONLY_TOOL_ORDER) {
            if (isAllowedReadOnlyTool(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * 解析并分发标准 JSON-RPC 2.0 请求
     */
    public McpJsonRpcResponse handleJsonRpc(String rawBody) {
        long startTime = System.currentTimeMillis();
        JSONObject req;
        try {
            if (!StringUtils.hasText(rawBody)) {
                recordMetric("parse", "error", startTime);
                return McpJsonRpcResponse.error(
                        null, McpJsonRpcError.PARSE_ERROR, "Parse error: invalid JSON-RPC payload");
            }
            req = JSON.parseObject(rawBody);
            if (req == null) {
                recordMetric("parse", "error", startTime);
                return McpJsonRpcResponse.error(
                        null, McpJsonRpcError.PARSE_ERROR, "Parse error: invalid JSON-RPC payload");
            }
        } catch (Exception e) {
            recordMetric("parse", "error", startTime);
            return McpJsonRpcResponse.error(
                    null, McpJsonRpcError.PARSE_ERROR, "Parse error: invalid JSON-RPC payload");
        }

        Object id = req.get("id");
        if (id != null && !(id instanceof String || id instanceof Number)) {
            recordMetric("invalid", "error", startTime);
            return McpJsonRpcResponse.error(
                    null,
                    McpJsonRpcError.INVALID_REQUEST,
                    "Invalid Request: id must be string, number, or null");
        }

        String jsonrpc = req.getString("jsonrpc");
        String method = req.getString("method");
        if (!"2.0".equals(jsonrpc) || !StringUtils.hasText(method)) {
            recordMetric("invalid", "error", startTime);
            return McpJsonRpcResponse.error(
                    id,
                    McpJsonRpcError.INVALID_REQUEST,
                    "Invalid Request: jsonrpc must be '2.0' and method is required");
        }

        try {
            return switch (method) {
                case "initialize" -> handleInitialize(id, startTime);
                case "notifications/initialized", "ping" -> handleEmptyAck(id, method, startTime);
                case "tools/list" -> handleToolsList(id, startTime);
                case "tools/call" -> handleToolsCall(id, req, startTime);
                default -> {
                    recordMetric(method, "method_not_found", startTime);
                    yield McpJsonRpcResponse.error(
                            id, McpJsonRpcError.METHOD_NOT_FOUND, "Method not found: " + method);
                }
            };
        } catch (Exception e) {
            log.error("【MCP Server】处理方法 [{}] 异常: {}", method, e.getMessage(), e);
            recordMetric(method, "internal_error", startTime);
            return McpJsonRpcResponse.error(
                    id, McpJsonRpcError.INTERNAL_ERROR, "Internal error: " + e.getMessage());
        }
    }

    private McpJsonRpcResponse handleInitialize(Object id, long startTime) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", mcpConfig.getProtocolVersion());
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));

        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("name", mcpConfig.getServerName());
        serverInfo.put("version", mcpConfig.getServerVersion());
        result.put("serverInfo", serverInfo);
        result.put("instructions", SERVER_INSTRUCTIONS);

        recordMetric("initialize", "success", startTime);
        return McpJsonRpcResponse.success(id, result);
    }

    private McpJsonRpcResponse handleEmptyAck(Object id, String method, long startTime) {
        recordMetric(method, "success", startTime);
        return McpJsonRpcResponse.success(id, Map.of());
    }

    private McpJsonRpcResponse handleToolsList(Object id, long startTime) {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (String name : MCP_READ_ONLY_TOOL_ORDER) {
            if (!isAllowedReadOnlyTool(name)) {
                continue;
            }
            AiTool tool = toolRegistry.getTool(name);
            if (tool == null) {
                continue;
            }
            JSONObject inputSchema = extractInputSchema(tool);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", tool.getName());
            entry.put("description", tool.getDescription());
            entry.put("inputSchema", inputSchema);
            tools.add(entry);
        }
        recordMetric("tools/list", "success", startTime);
        return McpJsonRpcResponse.success(id, Map.of("tools", tools));
    }

    private McpJsonRpcResponse handleToolsCall(Object id, JSONObject req, long startTime) {
        Object rawParams = req.get("params");
        if (!(rawParams instanceof JSONObject params)) {
            recordMetric("tools/call", "invalid_params", startTime);
            return McpJsonRpcResponse.error(
                    id, McpJsonRpcError.INVALID_PARAMS, "Invalid params: params object is required");
        }

        String toolName = params.getString("name");
        if (!StringUtils.hasText(toolName)) {
            recordMetric("tools/call", "invalid_params", startTime);
            return McpJsonRpcResponse.error(
                    id, McpJsonRpcError.INVALID_PARAMS, "Invalid params: tool name is required");
        }
        toolName = toolName.trim();

        if (!isAllowedReadOnlyTool(toolName)) {
            log.warn("【MCP Server】拒绝非白名单或非只读工具调用: {}", toolName);
            recordMetric("tools/call", "forbidden_tool", startTime);
            return McpJsonRpcResponse.error(
                    id,
                    McpJsonRpcError.INVALID_PARAMS,
                    "Tool is not exposed via read-only MCP server: " + toolName);
        }

        Object rawArgs = params.get("arguments");
        if (rawArgs != null && !(rawArgs instanceof JSONObject)) {
            recordMetric("tools/call", "invalid_params", startTime);
            return McpJsonRpcResponse.error(
                    id,
                    McpJsonRpcError.INVALID_PARAMS,
                    "Invalid params: arguments must be a JSON object");
        }
        JSONObject args = rawArgs == null ? new JSONObject() : (JSONObject) rawArgs;

        String callId = "mcp-" + UUID.randomUUID().toString().substring(0, 8);
        ToolExecutionRecord rec = toolRegistry.executeTool(callId, toolName, args.toJSONString(), null);

        boolean isError = !"SUCCESS".equals(rec.getStatus());
        String factText = rec.getResultFactJson() == null ? "" : rec.getResultFactJson();

        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", "text");
        textItem.put("text", factText);

        Map<String, Object> callResult = new LinkedHashMap<>();
        callResult.put("content", List.of(textItem));
        callResult.put("isError", isError);

        recordMetric("tools/call", isError ? "tool_error" : "success", startTime);
        return McpJsonRpcResponse.success(id, callResult);
    }

    private JSONObject extractInputSchema(AiTool tool) {
        JSONObject def = tool.getToolDefinition();
        if (def != null) {
            JSONObject function = def.getJSONObject("function");
            if (function != null) {
                JSONObject params = function.getJSONObject("parameters");
                if (params != null) {
                    return params;
                }
            }
        }
        JSONObject fallback = new JSONObject();
        fallback.put("type", "object");
        fallback.put("properties", new JSONObject());
        return fallback;
    }

    private void recordMetric(String method, String status, long startTimeMs) {
        if (aiMetricsCollector != null) {
            long durationMs = Math.max(0L, System.currentTimeMillis() - startTimeMs);
            aiMetricsCollector.recordMcpRequest(method, status, durationMs);
        }
    }
}
