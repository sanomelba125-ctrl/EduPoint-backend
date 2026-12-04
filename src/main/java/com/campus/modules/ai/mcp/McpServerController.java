package com.campus.modules.ai.mcp;

import cn.dev33.satoken.stp.StpUtil;
import com.campus.common.annotation.RateLimit;
import com.campus.modules.ai.config.AiMcpConfig;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 标准 MCP (Model Context Protocol) HTTP JSON-RPC 2.0 端点
 * 路由前缀: /mcp (结合 context-path /api 对外暴露为 /api/mcp 与 /api/mcp/health)
 */
@Slf4j
@RestController
@RequestMapping("/mcp")
public class McpServerController {

    private static final String BEARER_PREFIX = "Bearer ";

    private final AiMcpConfig mcpConfig;
    private final McpServerService mcpServerService;
    private final BooleanSupplier sessionAuthenticatedSupplier;

    @Autowired
    public McpServerController(AiMcpConfig mcpConfig, McpServerService mcpServerService) {
        this(mcpConfig, mcpServerService, () -> {
            try {
                return StpUtil.isLogin();
            } catch (Exception ignored) {
                return false;
            }
        });
    }

    McpServerController(
            AiMcpConfig mcpConfig,
            McpServerService mcpServerService,
            BooleanSupplier sessionAuthenticatedSupplier) {
        this.mcpConfig = mcpConfig;
        this.mcpServerService = mcpServerService;
        this.sessionAuthenticatedSupplier = sessionAuthenticatedSupplier;
    }

    /**
     * MCP Server 健康探针与元数据摘要（严禁返回任何密钥/Token 明文）
     */
    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> health() {
        boolean enabled = mcpConfig.isEnabled();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", enabled ? "UP" : "DISABLED");
        body.put("serverName", mcpConfig.getServerName());
        body.put("serverVersion", mcpConfig.getServerVersion());
        body.put("protocolVersion", mcpConfig.getProtocolVersion());
        body.put("exposedToolCount", enabled ? mcpServerService.getExposedToolNames().size() : 0);
        body.put("authMode", resolveAuthMode());

        return ResponseEntity.status(enabled ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    /**
     * 标准 MCP JSON-RPC 2.0 调度入口
     */
    @RateLimit(
            key = "rate_limit:ai:mcp:ip",
            count = 60,
            windowMs = 60000L,
            limitType = RateLimit.LimitType.IP,
            message = "MCP 请求过于频繁，请稍后再试")
    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<McpJsonRpcResponse> handleJsonRpc(
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request) {
        if (!mcpConfig.isEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(McpJsonRpcResponse.error(
                            null, McpJsonRpcError.SERVER_DISABLED, "MCP server is disabled"));
        }

        if (!isAuthorized(request)) {
            log.warn("【MCP Server】拒绝未授权请求: remoteAddr={}", request != null ? request.getRemoteAddr() : "unknown");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(McpJsonRpcResponse.error(
                            null, McpJsonRpcError.UNAUTHORIZED, "Unauthorized MCP request"));
        }

        McpJsonRpcResponse response = mcpServerService.handleJsonRpc(rawBody);
        return ResponseEntity.ok(response);
    }

    private String resolveAuthMode() {
        if (mcpConfig.hasAuthToken()) {
            return "token_or_session";
        }
        return mcpConfig.isAllowLocalhostWithoutToken() ? "localhost_or_session" : "session_only";
    }

    private boolean isAuthorized(HttpServletRequest request) {
        boolean hasSession = sessionAuthenticatedSupplier != null && sessionAuthenticatedSupplier.getAsBoolean();
        if (mcpConfig.hasAuthToken()) {
            String providedToken = extractBearerToken(request);
            return matchesConfiguredToken(providedToken, mcpConfig.getAuthToken()) || hasSession;
        }
        return hasSession || (mcpConfig.isAllowLocalhostWithoutToken() && isDirectLocalhost(request));
    }

    private String extractBearerToken(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (!StringUtils.hasText(authHeader)) {
            return null;
        }
        if (authHeader.length() >= BEARER_PREFIX.length()
                && authHeader.substring(0, BEARER_PREFIX.length()).equalsIgnoreCase(BEARER_PREFIX)) {
            return authHeader.substring(BEARER_PREFIX.length()).trim();
        }
        return null;
    }

    private boolean matchesConfiguredToken(String providedToken, String configuredToken) {
        if (!StringUtils.hasText(providedToken) || !StringUtils.hasText(configuredToken)) {
            return false;
        }
        byte[] providedBytes = providedToken.getBytes(StandardCharsets.UTF_8);
        byte[] configuredBytes = configuredToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(providedBytes, configuredBytes);
    }

    private boolean isDirectLocalhost(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        if (StringUtils.hasText(request.getHeader("X-Forwarded-For"))
                || StringUtils.hasText(request.getHeader("X-Real-IP"))
                || StringUtils.hasText(request.getHeader("Forwarded"))) {
            return false;
        }
        String remoteAddr = request.getRemoteAddr();
        return "127.0.0.1".equals(remoteAddr)
                || "::1".equals(remoteAddr)
                || "0:0:0:0:0:0:0:1".equals(remoteAddr);
    }
}
