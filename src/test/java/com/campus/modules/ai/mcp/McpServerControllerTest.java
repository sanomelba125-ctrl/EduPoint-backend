package com.campus.modules.ai.mcp;

import com.alibaba.fastjson2.JSONObject;
import com.campus.common.exception.GlobalExceptionHandler;
import com.campus.modules.ai.agent.tool.AiTool;
import com.campus.modules.ai.agent.tool.AiToolEnum;
import com.campus.modules.ai.agent.tool.AiToolResults;
import com.campus.modules.ai.agent.tool.ToolRegistry;
import com.campus.modules.ai.config.AiMcpConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("Day 5-6: McpServerController 鉴权矩阵与协议端点 MockMvc 测试")
class McpServerControllerTest {

    private AiMcpConfig mcpConfig;
    private McpServerService mcpServerService;
    private AtomicBoolean sessionLoggedIn;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        List<AiTool> tools = new ArrayList<>();
        for (AiToolEnum toolEnum : AiToolEnum.values()) {
            AiTool tool = mock(AiTool.class);
            when(tool.getName()).thenReturn(toolEnum.getFunctionName());
            when(tool.getDescription()).thenReturn(toolEnum.getDescription());
            when(tool.isPublic()).thenReturn(toolEnum.isPublic());
            when(tool.execute(any(), any())).thenReturn(AiToolResults.ok(new JSONObject(Map.of("ok", true))));
            tools.add(tool);
        }
        ToolRegistry registry = new ToolRegistry(tools);
        registry.init();

        mcpConfig = new AiMcpConfig();
        mcpServerService = new McpServerService(registry, mcpConfig);
        sessionLoggedIn = new AtomicBoolean(false);

        McpServerController controller = new McpServerController(mcpConfig, mcpServerService, sessionLoggedIn::get);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("GET /mcp/health 返回 UP 状态、工具数 3，且绝不泄露配置 Token")
    void healthShouldReturnUpWithoutLeakingToken() throws Exception {
        mcpConfig.setAuthToken("super-secret-mcp-token-value");

        mockMvc.perform(get("/mcp/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.serverName").value("edupoint-campus-mcp"))
                .andExpect(jsonPath("$.protocolVersion").value("2024-11-05"))
                .andExpect(jsonPath("$.exposedToolCount").value(3))
                .andExpect(jsonPath("$.authMode").value("token_or_session"))
                .andExpect(content().string(not(containsString("super-secret-mcp-token-value"))));
    }

    @Test
    @DisplayName("配置 authToken 时：即使本机 127.0.0.1 无正确 Bearer 也必须拒绝（仅正确 Token 或登录态放行）")
    void shouldEnforceBearerTokenEvenOnLocalhostWhenConfigured() throws Exception {
        mcpConfig.setAuthToken("valid-mcp-token-2026");
        String pingBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

        // 1. 本机无 Bearer -> 401
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value(McpJsonRpcError.UNAUTHORIZED));

        // 2. 错误 Bearer -> 401
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value(McpJsonRpcError.UNAUTHORIZED));

        // 3. 正确 Bearer -> 200
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("10.0.0.8");
                            return req;
                        })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer valid-mcp-token-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value(1));

        // 4. 无 Bearer 但已登录 Sa-Token 会话 -> 200
        sessionLoggedIn.set(true);
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("10.0.0.8");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1));
    }

    @Test
    @DisplayName("未配置 authToken 时：仅放行无代理头的本机直连或已登录会话，严禁代理转发头绕过")
    void shouldAllowDirectLocalhostOrSessionOnlyWhenTokenBlank() throws Exception {
        mcpConfig.setAuthToken("");
        String pingBody = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}";

        // 1. 本机直连 127.0.0.1 无转发头 -> 200
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(2));

        // 2. 本机 127.0.0.1 但携带 X-Forwarded-For 代理头 -> 401
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .header("X-Forwarded-For", "203.0.113.5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value(McpJsonRpcError.UNAUTHORIZED));

        // 3. 非本机 IP 无登录态 -> 401
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("10.0.0.8");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isUnauthorized());

        // 4. 非本机 IP + 已登录态 -> 200
        sessionLoggedIn.set(true);
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("10.0.0.8");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isOk());

        // 5. 关闭 allowLocalhostWithoutToken 且无登录态 -> 本机也拒绝 401
        sessionLoggedIn.set(false);
        mcpConfig.setAllowLocalhostWithoutToken(false);
        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pingBody))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("MCP 开关关闭时 /mcp 与 /mcp/health 均返回 503")
    void shouldReturn503WhenDisabled() throws Exception {
        mcpConfig.setEnabled(false);

        mockMvc.perform(get("/mcp/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DISABLED"))
                .andExpect(jsonPath("$.exposedToolCount").value(0));

        mockMvc.perform(post("/mcp")
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value(McpJsonRpcError.SERVER_DISABLED));
    }
}
