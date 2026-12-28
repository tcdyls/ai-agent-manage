package com.agent.manage.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.beans.TypeMismatchException;

/** 参数错误不回显输入值，未知异常只在本地留脱敏证据。 */
@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    public record Failure(String code, String message) {
    }

    /** SSE 客户端已关闭连接，不能再把 JSON 错误写回事件流。后台任务仍独立运行。 */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void disconnected() {
        LOG.debug("客户端异步连接已关闭");
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> expected(ApiException error) {
        var body = new java.util.LinkedHashMap<>(error.details());
        body.put("code", error.code());
        body.put("message", error.getMessage());
        return ResponseEntity.status(error.status()).body(body);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Failure> unexpected(Exception error) {
        if (error instanceof TypeMismatchException) {
            return ResponseEntity.badRequest().body(new Failure("BAD_REQUEST", "请求参数类型错误"));
        }
        if (error instanceof HttpMessageNotReadableException) {
            return ResponseEntity.badRequest().body(new Failure("BAD_REQUEST", "请求体格式错误"));
        }
        if (error instanceof ErrorResponse response && response.getStatusCode().is4xxClientError()) {
            return ResponseEntity.status(response.getStatusCode()).body(new Failure("BAD_REQUEST", "请检查路径、请求头和参数"));
        }
        SafeLog.error(LOG, "本地接口处理失败", error);
        return ResponseEntity.internalServerError().body(new Failure("INTERNAL_ERROR", "服务处理失败，请检查平台日志"));
    }
}
