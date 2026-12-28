package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.project.ProjectCommands;
import com.agent.manage.project.ProjectService;
import com.agent.manage.project.ProjectTurn;
import com.agent.manage.task.TaskStore.Task;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
    void followsCatalogCursorsAndRejectsARepeatedCursor() throws Exception {
        StubProcess process = new StubProcess("catalog");
        try (CodexClient client = process.client()) {
            JsonNode catalog = client.models();
            assertEquals(2, catalog.size());
            assertEquals("first", catalog.get(0).path("model").asText());
            assertEquals("second", catalog.get(1).path("model").asText());
        }
        try (CodexClient client = new StubProcess("loop").client()) {
            assertEquals("MODEL_CATALOG_INVALID", assertThrows(ApiException.class, client::models).code());
        }
    }

    @Test
    void omitsEffortInsteadOfSendingANullOrInventedSetting() throws Exception {
        StubProcess process = new StubProcess("writer");
        try (CodexClient client = process.client()) {
            String thread = client.open(null, "stub");
            CompletableFuture<String> done = new CompletableFuture<>();
            client.start(thread, "no-effort", ignored -> { }, (state, code) -> done.complete(state), "stub", null, null);
            assertEquals("stub", process.started.path("model").asText());
            assertFalse(process.started.has("effort"));
            process.finish("completed");
            assertEquals("COMPLETED", done.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void refusesUnexpectedModelAndToolsInTextMode() throws Exception {
        StubProcess process = new StubProcess("writer");
        try (CodexClient client = process.client()) {
            assertEquals("MODEL_MISMATCH", assertThrows(ApiException.class, () -> client.open(null, "other")).code());
        }
        StubProcess text = new StubProcess("designer");
        try (CodexClient client = text.client()) {
            String thread = client.open(null, "stub");
            assertFalse(text.opened.has("dynamicTools"));
            CompletableFuture<String> done = new CompletableFuture<>();
            client.start(thread, "text", ignored -> { }, (state, code) -> done.complete(state));
            JsonNode rejected = text.tool(thread, "current", "read_file", Map.of("path", "test.txt"));
            assertFalse(rejected.path("success").asBoolean(true));
            assertEquals("TOOL_DENIED", rejected.at("/contentItems/0/text").asText());
            text.finish("completed");
            assertEquals("COMPLETED", done.get(3, TimeUnit.SECONDS));
        }
    }

    /** 只有绑定线程、轮次、项目均正确时才能收到文件内容，提案本身不产生写入。 */
    @Test
    void bindsToolsToTheActiveProjectAndAllowsOneProposal() throws Exception {
        Task task = mock(Task.class);
        when(task.projectId()).thenReturn("bound");
        when(task.deliveryType()).thenReturn("TEXT");
        ProjectService projects = mock(ProjectService.class);
        ProjectCommands commands = mock(ProjectCommands.class);
        when(projects.read("bound", "test.txt")).thenReturn("visible");
        var change = new ProjectService.Change("test.txt", "visible", "new", "-visible\n+new", "digest");
        when(projects.preview("bound", "test.txt", "new")).thenReturn(change);
        ProjectTurn project = new ProjectTurn(task, projects, commands);
        StubProcess process = new StubProcess("writer");
        try (CodexClient client = process.client()) {
            String thread = client.open(null, "stub", true);
            assertEquals("project", process.opened.at("/dynamicTools/0/name").asText());
            CompletableFuture<String> done = new CompletableFuture<>();
            client.start(thread, "read", ignored -> { }, (state, code) -> done.complete(state), "stub", "high", project);
            Map<String, String> read = Map.of("path", "test.txt", "projectId", "other");
            assertFalse(process.tool("different", "current", "read_file", read).path("success").asBoolean(true));
            assertFalse(process.tool(thread, "previous", "read_file", read).path("success").asBoolean(true));
            JsonNode allowed = process.tool(thread, "current", "read_file", read);
            assertTrue(allowed.path("success").asBoolean());
            assertEquals("visible", allowed.at("/contentItems/0/text").asText());
            verify(projects).read("bound", "test.txt");
            verify(projects, never()).read("other", "test.txt");
            var preview = Map.of("path", "test.txt", "content", "new", "reason", "示例", "impact", "单文件",
                "verification", "核对修改内容");
            assertTrue(process.tool(thread, "current", "propose_file", preview).path("success").asBoolean());
            JsonNode repeated = process.tool(thread, "current", "propose_command", Map.of());
            assertEquals("OPERATION_LIMIT", repeated.at("/contentItems/0/text").asText());
            process.finish("completed");
            assertEquals("COMPLETED", done.get(3, TimeUnit.SECONDS));
            assertEquals(change, project.operation().change());
            verify(projects, never()).apply("bound", change);
            verifyNoInteractions(commands);
        }
    }

    @Test
    void distinguishesUsageFromInvalidCredentialsAndTransientFailure() {
        assertEquals("MODEL_UNAVAILABLE", CodexRpc.failureCode(JSON.valueToTree(Map.of("code", "model_not_found"))));
        assertEquals("MODEL_UNAVAILABLE", CodexRpc.failureCode(JSON.valueToTree(Map.of("code", "model_access_denied"))));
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
        private final LinkedBlockingQueue<JsonNode> tools = new LinkedBlockingQueue<>();
        private JsonNode opened;
        private JsonNode started;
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
                case "model/list" -> {
                    assertTrue(params.path("includeHidden").asBoolean());
                    boolean first = !params.has("cursor");
                    if (!first) {
                        assertEquals("next", params.path("cursor").asText());
                    }
                    result = Map.of("data", List.of(Map.of("model", first ? "first" : "second")),
                        "nextCursor", first || "loop".equals(agent) ? "next" : "");
                }
                case "skills/list" -> result = Map.of("data", List.of(Map.of(
                    "cwd", data.toString(), "skills", List.of(), "errors", List.of())));
                case "thread/start", "thread/resume" -> {
                    opened = params;
                    result = Map.of("thread", Map.of("id", thread), "model", "stub",
                        "modelProvider", CodexClient.PROVIDER, "cwd", data.toString(), "approvalPolicy", "never",
                        "sandbox", Map.of("type", "readOnly", "networkAccess", false), "instructionSources", List.of());
                }
                case "turn/start" -> {
                    started = params;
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
                    if (id.asInt() == 700) {
                        tools.add(request.path("result"));
                    } else {
                        denial.complete(request.path("result"));
                    }
                    return;
                }
            }
            emit(Map.of("id", id, "result", result));
        }

        private JsonNode tool(String requested, String turn, String name, Map<String, ?> args) throws Exception {
            emit(Map.of("method", "item/tool/call", "id", 700, "params", Map.of("threadId", requested,
                "turnId", turn, "namespace", "project", "tool", name, "arguments", args)));
            return tools.poll(3, TimeUnit.SECONDS);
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
