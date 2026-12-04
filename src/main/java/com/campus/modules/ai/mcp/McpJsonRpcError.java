package com.campus.modules.ai.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * JSON-RPC 2.0 标准错误对象
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class McpJsonRpcError {

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    public static final int SERVER_DISABLED = -32000;
    public static final int UNAUTHORIZED = -32001;

    private int code;

    private String message;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Object data;

    public McpJsonRpcError(int code, String message) {
        this(code, message, null);
    }
}
