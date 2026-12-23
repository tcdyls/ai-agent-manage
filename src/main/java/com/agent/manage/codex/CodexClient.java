package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 单角色对话协议。每个进程最多有一个活动轮次，角色之间不共享队列。 */
final class CodexClient implements AutoCloseable {
    static final String PROVIDER = "openai_chatgpt_plan";
    private static final Logger LOG = LoggerFactory.getLogger(CodexClient.class);

    private final String agentId;
    private final long generation;
    private final Path home;
    private final Path workspace;
    private final CodexRpc rpc;
    private final AtomicReference<Turn> active = new AtomicReference<>();
    private volatile long lastUsed = System.nanoTime();
    private volatile String threadId;

    CodexClient(String agentId, long generation, Path home, Path workspace, Process process) {
        this.agentId = agentId;
        this.generation = generation;
        this.home = home;
        this.workspace = workspace;
        this.rpc = new CodexRpc(agentId, process);
    }

    /** 只在首次使用时握手。恢复会话必须核对实际的线程、工作区与提供方。 */
    String open(String requestedId, String model) {
        if (threadId == null) {
            initialize();
        }
        if (threadId != null && threadId.equals(requestedId)) {
            return threadId;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("modelProvider", PROVIDER);
        params.put("cwd", workspace.toString());
        params.put("sandbox", "read-only");
        params.put("approvalPolicy", "never");
        params.put("developerInstructions", "仅按用户要求生成文本，不调用任何工具，不访问文件或网络。");
        if (model != null && !model.isBlank()) {
            params.put("model", model);
        }
        if (requestedId == null) {
            params.put("environments", List.of());
            params.put("ephemeral", "verify".equals(agentId));
        } else {
            params.put("threadId", requestedId);
            params.put("excludeTurns", true);
        }
        JsonNode result = rpc.call(requestedId == null ? "thread/start" : "thread/resume", params);
        String actualId = result.path("thread").path("id").asText("");
        if (actualId.isBlank() || (requestedId != null && !requestedId.equals(actualId))) {
            throw new ApiException(409, "THREAD_MISMATCH", "Codex 返回的会话标识不匹配");
        }
        if (!PROVIDER.equals(result.path("modelProvider").asText())
            || !"readOnly".equals(result.path("sandbox").path("type").asText())
            || result.path("sandbox").path("networkAccess").asBoolean(true)
            || !"never".equals(result.path("approvalPolicy").asText())
            || !workspace.equals(Path.of(result.path("cwd").asText()))
            || !result.path("instructionSources").isEmpty()) {
            throw new ApiException(409, "UNSAFE_THREAD", "会话提供方、工作目录或工具权限不符合文本模式要求");
        }
        threadId = actualId;
        LOG.info("会话就绪 agent={} thread={} resumed={}", agentId, actualId, requestedId != null);
        return actualId;
    }

    /** 固定客户端标识须与平台注册 OAuth 时的 agent_name_hint 一致。 */
    private void initialize() {
        rpc.listen(this::receive);
        JsonNode result = rpc.call("initialize", Map.of(
            "clientInfo", Map.of("name", "ai_agent_manage", "title", "AI Agent Manage", "version", "0.1.0"),
            "capabilities", Map.of("experimentalApi", true)));
        if (!home.equals(Path.of(result.path("codexHome").asText()))) {
            throw new ApiException(409, "UNSAFE_HOME", "Codex 运行目录未隔离");
        }
        rpc.initialized();
    }

    /** 先注册待启动轮次，接收早于 RPC 返回的事件。获得 turnId 后再逐条检查归属。 */
    String start(String requestedId, String input, Consumer<String> delta, BiConsumer<String, String> finished) {
        if (!requestedId.equals(threadId)) {
            throw new ApiException(409, "THREAD_MISMATCH", "当前会话与执行目标不一致");
        }
        Turn turn = new Turn(requestedId);
        if (!active.compareAndSet(null, turn)) {
            throw new ApiException(409, "AGENT_BUSY", "角色正在执行任务");
        }
        try {
            // 续聊也必须显式传空执行环境，防止恢复后继承默认本地环境。
            JsonNode response = rpc.call("turn/start", Map.of(
                "threadId", requestedId, "input", text(input), "environments", List.of()));
            turn.id = response.path("turn").path("id").asText("");
            if (turn.id.isBlank()) {
                close();
                throw new ApiException(502, "CODEX_UNCERTAIN", "未获取到轮次标识，请核对进度");
            }
            Thread.ofVirtual().name("codex-turn-" + agentId).start(() -> stream(turn, delta, finished));
            return turn.id;
        } catch (RuntimeException e) {
            active.compareAndSet(turn, null);
            throw e;
        }
    }

    /** 透传给业务层之前只保留当前会话的可见文本和结束信号。 */
    private void receive(JsonNode event) {
        Turn turn = active.get();
        if (turn == null) {
            return;
        }
        if (event.isNull()) {
            turn.events.add(event);
            return;
        }
        String method = event.path("method").asText();
        JsonNode params = event.path("params");
        if (turn.thread.equals(params.path("threadId").asText())
            && ("item/agentMessage/delta".equals(method) || "turn/completed".equals(method))) {
            turn.events.add(event);
        }
    }

    /** 单独的轮次线程按序投递，回调中操作数据库或 SSE 不阻塞 RPC 回复。 */
    private void stream(Turn turn, Consumer<String> delta, BiConsumer<String, String> finished) {
        String status = "PENDING_REVIEW";
        String code = "CODEX_DISCONNECTED";
        try {
            while (true) {
                // 生成过程中未返回文本不表示空闲，只有进程断开或明确结束才能停止。
                JsonNode event = turn.events.take();
                if (event.isNull()) {
                    close();
                    break;
                }
                JsonNode params = event.path("params");
                if ("turn/completed".equals(event.path("method").asText())) {
                    JsonNode result = params.path("turn");
                    if (!turn.id.equals(result.path("id").asText())) {
                        continue;
                    }
                    status = switch (result.path("status").asText()) {
                        case "completed" -> "COMPLETED";
                        case "interrupted" -> "INTERRUPTED";
                        case "failed" -> "FAILED";
                        default -> "PENDING_REVIEW";
                    };
                    code = "FAILED".equals(status) ? CodexRpc.failureCode(result.path("error")) : null;
                    break;
                }
                if (turn.id.equals(params.path("turnId").asText())) {
                    delta.accept(params.path("delta").asText());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            SafeLog.error(LOG, "轮次线程中断 agent=" + agentId, e);
        } catch (RuntimeException e) {
            close();
            SafeLog.error(LOG, "轮次处理失败 agent=" + agentId, e);
        } finally {
            touch();
            active.compareAndSet(turn, null);
        }
        try {
            finished.accept(status, code);
        } catch (RuntimeException e) {
            SafeLog.error(LOG, "轮次结束处理失败 agent=" + agentId, e);
        }
    }

    /** 追加指令必须由期望的活动轮次接收。 */
    void steer(String thread, String turn, String input) {
        requireActive(thread, turn);
        JsonNode result = rpc.call("turn/steer", Map.of(
            "threadId", thread, "expectedTurnId", turn, "input", text(input)));
        if (!turn.equals(result.path("turnId").asText())) {
            throw new ApiException(409, "TURN_MISMATCH", "追加目标不匹配");
        }
    }

    /** 等待 RPC 接收中断请求，最终状态仍由事件流处理。 */
    void interrupt(String thread, String turn) {
        Turn interrupted = requireActive(thread, turn);
        rpc.call("turn/interrupt", Map.of("threadId", thread, "turnId", turn));
        // 仅为已确认接收的取消请求设置宽限期。丢失终态时关闭这一轮所属进程，结果留待核对。
        CompletableFuture.delayedExecutor(30, TimeUnit.SECONDS).execute(() -> {
            if (active.get() == interrupted) {
                interrupted.events.offer(com.fasterxml.jackson.databind.node.NullNode.getInstance());
            }
        });
    }

    /** 拒绝已经结束或来自另一个会话的控制请求。 */
    private Turn requireActive(String thread, String turn) {
        Turn current = active.get();
        if (current == null || !current.thread.equals(thread) || !turn.equals(current.id)) {
            throw new ApiException(409, "TURN_MISMATCH", "目标轮次已结束或不属于该会话");
        }
        return current;
    }

    /** 只构造纯文本输入，用户内容不能指定工具或文件类型。 */
    private static List<Map<String, String>> text(String input) {
        return List.of(Map.of("type", "text", "text", input));
    }

    boolean alive() {
        return rpc.alive();
    }

    long generation() {
        return generation;
    }

    boolean busy() {
        return active.get() != null;
    }

    void touch() {
        lastUsed = System.nanoTime();
    }

    long idleNanos() {
        return System.nanoTime() - lastUsed;
    }

    @Override
    public void close() {
        rpc.close();
    }

    /** 该队列的生命周期限定在单轮次，断线信号和最终状态均按到达顺序处理。 */
    private static final class Turn {
        private final String thread;
        private final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        private volatile String id;

        private Turn(String thread) {
            this.thread = thread;
        }
    }
}
