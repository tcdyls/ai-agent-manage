package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 以实际换行 JSON 验证消息竞态、审批同号、控制命令归属和断线处理。 */
@Timeout(10)
class CodexClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir
    Path data;

    @Test
    void routesIdenticalRequestIdsPerProcessAndChecksTheActiveTurn() throws Exception {
        StubProcess first = new StubProcess("writer");
        StubProcess second = new StubProcess("designer");
        try (CodexClient writer = first.client(); CodexClient designer = second.client()) {
            String threadA = writer.open(null, "");
            String threadB = designer.open(null, "");
            StringBuilder a = new StringBuilder();
            StringBuilder b = new StringBuilder();
            CompletableFuture<String> resultA = new CompletableFuture<>();
            CompletableFuture<String> resultB = new CompletableFuture<>();
            writer.start(threadA, "A", a::append, (status, code) -> resultA.complete(status));
            designer.start(threadB, "B", b::append, (status, code) -> resultB.complete(status));
            assertTrue(writer.busy() && designer.busy());
            assertThrows(ApiException.class, () -> writer.interrupt(threadB, "current"));
            writer.steer(threadA, "current", "revise");
            writer.interrupt(threadA, "current");
            second.finish("completed");
            assertEquals("INTERRUPTED", resultA.get(3, TimeUnit.SECONDS));
            assertEquals("COMPLETED", resultB.get(3, TimeUnit.SECONDS));
            assertEquals("writer", a.toString());
            assertEquals("designer", b.toString());
            assertEquals("decline", first.denial.get(3, TimeUnit.SECONDS).path("decision").asText());
            assertEquals("turn", second.denial.get(3, TimeUnit.SECONDS).path("scope").asText());
            assertThrows(ApiException.class, () -> writer.steer(threadA, "current", "late"));
        }
    }

    @Test
    void rejectsWrongResumeTargetAndReportsDisconnectedTurnAsUncertain() throws Exception {
        StubProcess process = new StubProcess("writer");
        try (CodexClient writer = process.client()) {
            String thread = writer.open(null, "");
            ApiException error = assertThrows(ApiException.class, () -> writer.open("wrong", ""));
            assertEquals("THREAD_MISMATCH", error.code());
            CompletableFuture<String> result = new CompletableFuture<>();
            writer.start(thread, "A", ignored -> { }, (status, code) -> result.complete(status));
            process.destroy();
            assertEquals("PENDING_REVIEW", result.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void distinguishesUsageFromInvalidCredentialsAndTransientFailure() {
        assertEquals("USAGE_LIMIT", CodexRpc.failureCode(JSON.valueToTree(
            Map.of("code", "subscription_sharing_usage_limit_exceeded"))));
        assertEquals("AUTH_EXPIRED", CodexRpc.failureCode(JSON.valueToTree(Map.of("codexErrorInfo", "unauthorized"))));
        assertEquals("CODEX_FAILED", CodexRpc.failureCode(JSON.valueToTree(
            Map.of("code", "subscription_sharing_usage_unavailable"))));
    }

    /** 只复用 Java 内存管道，避免依赖主机是否安装 Codex，也不需要任何授权。 */
    private final class StubProcess extends Process {
        private final String agent;
        private final String thread;
        private final CompletableFuture<JsonNode> denial = new CompletableFuture<>();
        private final PipedInputStream stdout = new PipedInputStream(65536);
        private final PipedOutputStream server;
        private volatile boolean alive = true;

        private StubProcess(String agent) throws IOException {
            this.agent = agent;
            this.thread = "thread-" + agent;
            this.server = new PipedOutputStream(stdout);
        }

        private CodexClient client() {
            return new CodexClient(agent, 1, data, data, this);
        }

        /** 先投递旧轮次事件和同号审批，再发 turn/start 的同步回包。 */
        private void accept(JsonNode request) throws IOException {
            JsonNode id = request.path("id");
            JsonNode params = request.path("params");
            Object result;
            switch (request.path("method").asText()) {
                case "initialize" -> result = Map.of("codexHome", data.toString());
                case "initialized" -> {
                    return;
                }
                case "thread/start", "thread/resume" -> result = Map.of("thread", Map.of("id", thread),
                    "modelProvider", CodexClient.PROVIDER, "cwd", data.toString(), "approvalPolicy", "never",
                    "sandbox", Map.of("type", "readOnly", "networkAccess", false), "instructionSources", List.of());
                case "turn/start" -> {
                    assertTrue(params.path("environments").isArray() && params.path("environments").isEmpty());
                    String type = agent.equals("writer") ? "fileChange" : "permissions";
                    emit(Map.of("method", "item/" + type + "/requestApproval", "id", id, "params", params));
                    emit(Map.of("method", "item/agentMessage/delta", "params",
                        Map.of("threadId", thread, "turnId", "previous", "delta", "ignored")));
                    emit(Map.of("method", "item/agentMessage/delta", "params",
                        Map.of("threadId", thread, "turnId", "current", "delta", agent)));
                    result = Map.of("turn", Map.of("id", "current"));
                }
                case "turn/steer" -> result = Map.of("turnId", params.path("expectedTurnId").asText());
                case "turn/interrupt" -> {
                    finish("interrupted");
                    result = Map.of();
                }
                default -> {
                    denial.complete(request.path("result"));
                    return;
                }
            }
            emit(Map.of("id", id, "result", result));
        }

        private void finish(String status) throws IOException {
            emit(Map.of("method", "turn/completed", "params",
                Map.of("threadId", thread, "turn", Map.of("id", "current", "status", status))));
        }

        private void emit(Object message) throws IOException {
            server.write(JSON.writeValueAsBytes(message));
            server.write('\n');
            server.flush();
        }

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream() {
                @Override
                public void close() {
                    destroy();
                }

                @Override
                public void flush() throws IOException {
                    if (size() > 0) {
                        String line = toString(StandardCharsets.UTF_8);
                        reset();
                        accept(JSON.readTree(line));
                    }
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            return exitValue();
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException();
            }
            return 0;
        }

        @Override
        public void destroy() {
            alive = false;
            try {
                server.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
