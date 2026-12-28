package com.agent.manage.common;

/** 对外只返回预设提示，禁止包含第三方原始响应。 */
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final java.util.Map<String, Object> details;

    public ApiException(int status, String code, String message) {
        this(status, code, message, java.util.Map.of());
    }

    /** 仅传入可对客户端公开的定位信息，不能携带原始异常或文件内容。 */
    public ApiException(int status, String code, String message, java.util.Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(details));
    }

    public java.util.Map<String, Object> details() {
        return details;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
