package com.campus.modules.ai.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * JSON-RPC 2.0 标准响应信封（遵循 MCP HTTP 响应契约，不包裹业务 Result 包装）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class McpJsonRpcResponse {

    private String jsonrpc = "2.0";

    /** 保留 null 序列化，满足 JSON-RPC 2.0 对 parse/auth 错误回传 "id": null 的规范 */
    private Object id;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Object result;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private McpJsonRpcError error;

    public static McpJsonRpcResponse success(Object id, Object result) {
        return new McpJsonRpcResponse("2.0", id, result, null);
    }

    public static McpJsonRpcResponse error(Object id, int code, String message) {
        return new McpJsonRpcResponse("2.0", id, null, new McpJsonRpcError(code, message));
    }

    public static McpJsonRpcResponse error(Object id, int code, String message, Object data) {
        return new McpJsonRpcResponse("2.0", id, null, new McpJsonRpcError(code, message, data));
    }
}
