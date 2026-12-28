package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 一个进程一条 stdio 连接，响应和服务器主动发起的请求分别处理。 */
final class CodexRpc implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CodexRpc.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TIMEOUT_SECONDS = 30;

    private final String agentId;
    private final Process process;
    private final BufferedWriter writer;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();

    CodexRpc(String agentId, Process process) {
        this.agentId = agentId;
        this.process = process;
        writer = process.outputWriter(StandardCharsets.UTF_8);
    }

    /** 读线程只做 RPC 路由，数据库与 SSE 回调交由轮次线程处理。 */
    void listen(Consumer<JsonNode> events) {
        Thread.ofVirtual().name("codex-rpc-" + agentId).start(() -> {
            try (BufferedReader reader = process.inputReader(StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    JsonNode message = JSON.readTree(line);
                    if (!message.has("id")) {
                        events.accept(message);
                    } else if ("item/tool/call".equals(message.path("method").asText())) {
                        events.accept(message);
                    } else if (message.has("method")) {
                        deny(message);
                    } else {
                        CompletableFuture<JsonNode> response = pending.get(message.path("id").asLong(-1));
                        if (response != null) {
                            response.complete(message);
                        }
                    }
                }
                if (!closed.get()) {
                    LOG.warn("Codex 进程意外断开 agent={}", agentId);
                }
            } catch (IOException | RuntimeException e) {
                if (!closed.get()) {
                    SafeLog.error(LOG, "Codex 读取失败 agent=" + agentId, e);
                }
            } finally {
                close();
                events.accept(JSON.nullNode());
            }
        });
    }

    /** 仅回复来源进程的动态工具调用，原生命令、权限和文件审批仍一律拒绝。 */
    void toolResult(JsonNode id, boolean success, String text) {
        try {
            send(Map.of("id", id, "result", Map.of("success", success,
                "contentItems", java.util.List.of(Map.of("type", "inputText", "text", text)))));
        } catch (IOException e) {
            throw disconnected("item/tool/call", e);
        }
    }

    /** 仅文本模式从不批准工具调用，同号审批请求只能回复到其来源进程。 */
    private void deny(JsonNode request) throws IOException {
        String method = request.path("method").asText();
        Object id = request.get("id");
        switch (method) {
            case "item/commandExecution/requestApproval", "item/fileChange/requestApproval" ->
                send(Map.of("id", id, "result", Map.of("decision", "decline")));
            case "item/permissions/requestApproval" ->
                send(Map.of("id", id, "result", Map.of("permissions", Map.of(), "scope", "turn")));
            default -> send(Map.of("id", id, "error", Map.of("code", -32601, "message", "Disabled in text mode")));
        }
        LOG.warn("已拒绝工具请求 agent={}", agentId);
    }

    /** 请求超时即丢弃整个连接，禁止把迟到的响应关联到后续任务。 */
    JsonNode call(String method, Object params) {
        long id = sequence.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            send(Map.of("method", method, "params", params, "id", id));
            JsonNode message = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (message.hasNonNull("error")) {
                String code = failureCode(message.path("error"));
                if ("thread/resume".equals(method) && "CODEX_FAILED".equals(code)) {
                    throw new ApiException(409, "RESUME_FAILED", "原会话恢复失败，请核对进度后决定是否新建会话");
                }
                throw new ApiException(502, code, "Codex 拒绝了请求，请检查授权和模型配置");
            }
            return message.path("result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw disconnected(method, e);
        } catch (ExecutionException | TimeoutException | IOException e) {
            throw disconnected(method, e);
        } finally {
            pending.remove(id);
        }
    }

    /** 握手的最后一步不产生响应。 */
    void initialized() {
        try {
            send(Map.of("method", "initialized"));
        } catch (IOException e) {
            throw disconnected("initialized", e);
        }
    }

    /** 防止主动请求与审批答复写入同一行。 */
    private synchronized void send(Object message) throws IOException {
        if (closed.get()) {
            throw new IOException("Codex connection closed");
        }
        writer.write(JSON.writeValueAsString(message));
        writer.write('\n');
        writer.flush();
    }

    /** turn/start 断线时服务端可能已经接收任务，不能作为普通失败直接重试。 */
    private ApiException disconnected(String method, Exception cause) {
        close();
        SafeLog.error(LOG, "Codex 通讯失败 agent=" + agentId + " method=" + method, cause);
        String code = "turn/start".equals(method) ? "CODEX_UNCERTAIN" : "CODEX_DISCONNECTED";
        return new ApiException(503, code, "Codex 进程未响应或已断开");
    }

    /** 提取有限的业务错误类别，不记录可能包含凭据的第三方错误正文。 */
    static String failureCode(JsonNode error) {
        String details = error.toString();
        if (details.contains("subscription_sharing_usage_limit_exceeded") || details.contains("usageLimitExceeded")) {
            return "USAGE_LIMIT";
        }
        if (details.contains("subscription_sharing_invalid_user") || details.contains("unauthorized")
            || details.contains("invalid_token") || details.contains("401 Unauthorized")) {
            return "AUTH_EXPIRED";
        }
        if (details.contains("subscription_sharing_user_not_eligible")
            || details.contains("chatpass_v2_scope_not_authorized")) {
            return "PLAN_DENIED";
        }
        // 仅明确的模型拒绝会影响单个模型，临时故障和通用的 403 不能据此推断套餐权限。
        if (details.contains("model_not_found") || details.contains("model_not_available")
            || details.contains("model_not_supported") || details.contains("model_access_denied")) {
            return "MODEL_UNAVAILABLE";
        }
        return "CODEX_FAILED";
    }

    /** 异常退出的进程不可复用。 */
    boolean alive() {
        return !closed.get() && process.isAlive();
    }

    /** 先唤醒阻塞调用。等待 Windows 释放 SQLite 文件锁，防止换代进程与旧实例争用同一目录。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        pending.values().forEach(future -> future.completeExceptionally(new IOException("Codex disconnected")));
        if (!process.isAlive()) {
            return;
        }
        try {
            writer.close();
        } catch (IOException e) {
            SafeLog.error(LOG, "关闭 Codex 输入流失败 agent=" + agentId, e);
        }
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    LOG.warn("Codex 进程未在期限内释放 agent={}", agentId);
                }
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            SafeLog.error(LOG, "等待 Codex 退出时中断 agent=" + agentId, e);
        }
    }
}
