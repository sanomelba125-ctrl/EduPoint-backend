package com.campus.modules.ai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * 标准 MCP (Model Context Protocol) Server 协议对外暴露配置
 * 默认仅开放无副作用只读公开工具白名单，并采用 fail-closed 鉴权策略。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "ai.mcp")
public class AiMcpConfig {

    /** 是否启用标准 MCP Server 端点 (/api/mcp) */
    private boolean enabled = true;

    /** 可选独立 Bearer Token (生产建议通过环境变量 AI_MCP_TOKEN 注入) */
    private String authToken = "";

    /** 未配置独立 authToken 时，是否仅放行本机直连 (无代理转发头) 请求 */
    private boolean allowLocalhostWithoutToken = true;

    /** MCP serverInfo.name */
    private String serverName = "edupoint-campus-mcp";

    /** MCP serverInfo.version */
    private String serverVersion = "1.0.0";

    /** MCP 协商协议版本 */
    private String protocolVersion = "2024-11-05";

    public boolean hasAuthToken() {
        return StringUtils.hasText(authToken);
    }
}
