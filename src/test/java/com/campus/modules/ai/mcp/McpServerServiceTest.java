package com.campus.modules.ai.mcp;

import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.agent.tool.AiTool;
import com.campus.modules.ai.agent.tool.AiToolEnum;
import com.campus.modules.ai.agent.tool.AiToolResults;
import com.campus.modules.ai.agent.tool.ToolRegistry;
import com.campus.modules.ai.config.AiMcpConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

@DisplayName("Day 5-6: McpServerService JSON-RPC 2.0 协议与只读白名单隔离单测")
class McpServerServiceTest {

    private Map<AiToolEnum, AiTool> toolMocks;
    private SimpleMeterRegistry meterRegistry;
    private AiMcpConfig mcpConfig;
    private McpServerService mcpServerService;

    @BeforeEach
    void setUp() {
        toolMocks = new EnumMap<>(AiToolEnum.class);
        for (AiToolEnum toolEnum : AiToolEnum.values()) {
            AiTool mockTool = mock(AiTool.class);
            when(mockTool.getName()).thenReturn(toolEnum.getFunctionName());
            when(mockTool.getDescription()).thenReturn(toolEnum.getDescription());
            when(mockTool.isPublic()).thenReturn(toolEnum.isPublic());

            JSONObject props = new JSONObject();
            JSONObject kw = new JSONObject();
            kw.put("type", "string");
            props.put("keyword", kw);
            JSONObject params = new JSONObject();
            params.put("type", "object");
            params.put("properties", props);
            JSONObject fn = new JSONObject();
            fn.put("name", toolEnum.getFunctionName());
            fn.put("description", toolEnum.getDescription());
            fn.put("parameters", params);
            JSONObject def = new JSONObject();
            def.put("type", "function");
            def.put("function", fn);
            when(mockTool.getToolDefinition()).thenReturn(def);

            when(mockTool.execute(isNull(), any(JSONObject.class)))
                    .thenAnswer(inv -> AiToolResults.ok(
                            new JSONObject(Map.of("tool", toolEnum.getFunctionName(), "hits", 1))));

            toolMocks.put(toolEnum, mockTool);
        }

        meterRegistry = new SimpleMeterRegistry();
        AiMetricsCollector metricsCollector = new AiMetricsCollector(meterRegistry);
        ToolRegistry toolRegistry = new ToolRegistry(List.copyOf(toolMocks.values()), metricsCollector);
        toolRegistry.init();

        mcpConfig = new AiMcpConfig();
        mcpServerService = new McpServerService(toolRegistry, mcpConfig, metricsCollector);
    }

    @Test
    @DisplayName("initialize / notifications/initialized / ping 返回标准 MCP 协议握手响应")
    @SuppressWarnings("unchecked")
    void shouldHandleLifecycleHandshakeAndPing() {
        McpJsonRpcResponse initResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}");
        assertNull(initResp.getError());
        assertEquals(1, initResp.getId());

        Map<String, Object> initResult = (Map<String, Object>) initResp.getResult();
        assertEquals("2024-11-05", initResult.get("protocolVersion"));
        Map<String, Object> serverInfo = (Map<String, Object>) initResult.get("serverInfo");
        assertEquals("edupoint-campus-mcp", serverInfo.get("name"));
        assertEquals("1.0.0", serverInfo.get("version"));
        Map<String, Object> capabilities = (Map<String, Object>) initResult.get("capabilities");
        assertNotNull(capabilities.get("tools"));

        McpJsonRpcResponse initializedResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":\"n-1\",\"method\":\"notifications/initialized\"}");
        assertNull(initializedResp.getError());
        assertEquals("n-1", initializedResp.getId());
        assertTrue(((Map<?, ?>) initializedResp.getResult()).isEmpty());

        McpJsonRpcResponse pingResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
        assertNull(pingResp.getError());
        assertTrue(((Map<?, ?>) pingResp.getResult()).isEmpty());
    }

    @Test
    @DisplayName("tools/list 严格只返回 3 个只读公开工具，绝不暴露 query_my_* 或 prepare_*")
    @SuppressWarnings("unchecked")
    void shouldExposeExactlyThreeReadOnlyPublicTools() {
        McpJsonRpcResponse listResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/list\"}");

        assertNull(listResp.getError());
        Map<String, Object> result = (Map<String, Object>) listResp.getResult();
        List<Map<String, Object>> tools = (List<Map<String, Object>>) result.get("tools");
        assertEquals(3, tools.size());

        List<String> names = tools.stream().map(t -> (String) t.get("name")).toList();
        assertEquals(
                List.of("search_platform_knowledge", "search_open_activities", "search_mall_gifts"),
                names);
        assertFalse(names.stream().anyMatch(n -> n.startsWith("query_my_") || n.startsWith("prepare_")));

        for (Map<String, Object> tool : tools) {
            JSONObject inputSchema = (JSONObject) tool.get("inputSchema");
            assertNotNull(inputSchema);
            assertEquals("object", inputSchema.getString("type"));
        }
    }

    @Test
    @DisplayName("tools/call 允许调用 3 个只读工具且强制以 studentId=null 执行，工具失败时标记 isError=true")
    @SuppressWarnings("unchecked")
    void shouldExecuteAllowedReadOnlyToolsWithNullStudentId() {
        for (AiToolEnum allowed : List.of(
                AiToolEnum.SEARCH_KNOWLEDGE,
                AiToolEnum.SEARCH_OPEN_ACTIVITIES,
                AiToolEnum.SEARCH_MALL_GIFTS)) {
            String req = "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\""
                    + allowed.getFunctionName() + "\",\"arguments\":{\"keyword\":\"志愿\"}}}";
            McpJsonRpcResponse resp = mcpServerService.handleJsonRpc(req);

            assertNull(resp.getError());
            Map<String, Object> result = (Map<String, Object>) resp.getResult();
            assertEquals(Boolean.FALSE, result.get("isError"));
            List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
            assertEquals(1, content.size());
            assertEquals("text", content.get(0).get("type"));
            assertTrue(String.valueOf(content.get(0).get("text")).contains(allowed.getFunctionName()));

            verify(toolMocks.get(allowed), times(1)).execute(isNull(), any(JSONObject.class));
        }

        // 工具业务失败时 MCP result.isError 必须为 true
        when(toolMocks.get(AiToolEnum.SEARCH_KNOWLEDGE).execute(isNull(), any(JSONObject.class)))
                .thenReturn(AiToolResults.error("未提供检索关键词"));
        McpJsonRpcResponse errToolResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"tools/call\",\"params\":{\"name\":\"search_platform_knowledge\",\"arguments\":{}}}");
        assertNull(errToolResp.getError());
        Map<String, Object> errResult = (Map<String, Object>) errToolResp.getResult();
        assertEquals(Boolean.TRUE, errResult.get("isError"));
    }

    @Test
    @DisplayName("tools/call 严格拦截私有工具与 HITL 写预检工具（返回 -32602 且零调用）")
    void shouldRejectPrivateAndWriteTools() {
        Set<AiToolEnum> forbiddenTools = Set.of(
                AiToolEnum.QUERY_POINTS,
                AiToolEnum.QUERY_ORDERS,
                AiToolEnum.PREPARE_ACTIVITY_SIGNUP,
                AiToolEnum.PREPARE_GIFT_EXCHANGE);

        for (AiToolEnum forbidden : forbiddenTools) {
            String req = "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"tools/call\",\"params\":{\"name\":\""
                    + forbidden.getFunctionName() + "\",\"arguments\":{}}}";
            McpJsonRpcResponse resp = mcpServerService.handleJsonRpc(req);

            assertNotNull(resp.getError());
            assertEquals(McpJsonRpcError.INVALID_PARAMS, resp.getError().getCode());
            assertTrue(resp.getError().getMessage().contains(forbidden.getFunctionName()));
            verify(toolMocks.get(forbidden), never()).execute(any(), any());
        }

        McpJsonRpcResponse unknownToolResp = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"tools/call\",\"params\":{\"name\":\"non_existent_tool\",\"arguments\":{}}}");
        assertNotNull(unknownToolResp.getError());
        assertEquals(McpJsonRpcError.INVALID_PARAMS, unknownToolResp.getError().getCode());
    }

    @Test
    @DisplayName("协议错误码与 Prometheus 指标校验：-32700 / -32600 / -32601")
    void shouldReturnStandardJsonRpcErrorsAndRecordMetrics() {
        McpJsonRpcResponse parseErr = mcpServerService.handleJsonRpc("{bad-json");
        assertNull(parseErr.getId());
        assertEquals(McpJsonRpcError.PARSE_ERROR, parseErr.getError().getCode());

        McpJsonRpcResponse invalidReq = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"1.0\",\"id\":30,\"method\":\"ping\"}");
        assertEquals(30, invalidReq.getId());
        assertEquals(McpJsonRpcError.INVALID_REQUEST, invalidReq.getError().getCode());

        McpJsonRpcResponse methodNotFound = mcpServerService.handleJsonRpc(
                "{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"resources/list\"}");
        assertEquals(31, methodNotFound.getId());
        assertEquals(McpJsonRpcError.METHOD_NOT_FOUND, methodNotFound.getError().getCode());

        double count = meterRegistry.get("campus.ai.mcp.requests.total")
                .tag("method", "resources/list")
                .tag("status", "method_not_found")
                .counter()
                .count();
        assertEquals(1.0, count);
    }
}
