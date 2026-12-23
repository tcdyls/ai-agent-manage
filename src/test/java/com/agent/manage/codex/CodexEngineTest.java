package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 启动参数和实际握手检查，不执行模型调用。 */
class CodexEngineTest {
    @TempDir
    Path data;

    @Test
    void forbidsUnexpectedRoleAndPathTraversal() {
        CodexEngine engine = new CodexEngine(new PlatformProperties(data, Path.of("codex.exe"), ""));
        ApiException error = assertThrows(ApiException.class, () -> engine.open("../writer", null, "test", 1L));
        assertEquals("INVALID_AGENT", error.code());
    }

    @Test
    void keepsCredentialsOffCommandLineAndIsolatesHome() {
        Path home = data.resolve("writer/codex-home");
        Path workspace = data.resolve("writer/workspace");
        ProcessBuilder builder = CodexEngine.processBuilder(Path.of("codex.exe"), home, workspace, "token-example");
        assertEquals(workspace.toFile(), builder.directory());
        assertEquals(home.toString(), builder.environment().get("CODEX_HOME"));
        assertEquals("token-example", builder.environment().get("ACCESS_TOKEN"));
        assertFalse(builder.environment().containsKey("OPENAI_API_KEY"));
        String command = String.join(" ", builder.command());
        assertFalse(command.contains("token-example"));
        assertTrue(command.contains("shell_tool=false"));
        assertTrue(command.contains("tool_search=false"));
        assertTrue(command.contains("use_memories=false"));
        assertTrue(command.contains("mcp_servers={}"));
    }

    /** 仅在指定真实程序时运行。占位凭据，创建临时线程后立即退出，不调用 turn/start。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void opensLocalThreadWithoutInference() {
        Path executable = Path.of(System.getProperty("codex.smoke.path"));
        CodexEngine engine = new CodexEngine(new PlatformProperties(data, executable, ""));
        try {
            String thread = engine.open("verify", null, "invalid-probe-only", 1L);
            assertFalse(thread.isBlank());
            assertEquals(thread, engine.open("verify", thread, "invalid-probe-only", 1L));
            String replacement = engine.open("verify", null, "invalid-probe-only", 2L);
            assertFalse(thread.equals(replacement));
        } finally {
            engine.closeAll();
        }
    }

    /** 真实 CLI + 本机模拟 Responses，验证消息格式、禁用工具、进程退出并恢复原线程。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void resumesRealCliThreadWithLocalResponsesStub() throws Exception {
        LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
        HttpServer server = stub(requests, CompletableFuture.completedFuture(null));
        try {
            String thread = null;
            for (int pass = 0; pass < 2; pass++) {
                try (CodexClient client = localClient(server, "writer", pass)) {
                    thread = client.open(thread, "");
                    CompletableFuture<String> done = new CompletableFuture<>();
                    StringBuilder reply = new StringBuilder();
                    client.start(thread, "marker-" + pass, reply::append, (status, code) -> done.complete(status));
                    assertEquals("COMPLETED", done.get(30, TimeUnit.SECONDS));
                    assertEquals("local-answer", reply.toString());
                    JsonNode request = requests.remove();
                    assertTrue(request.path("stream").asBoolean());
                    assertFalse(request.path("store").asBoolean(true));
                    assertTrue(request.path("input").toString().contains("marker-0"));
                    assertTrue(request.path("input").toString().contains("marker-" + pass));
                    List<String> tools = new ArrayList<>();
                    request.path("tools").forEach(tool ->
                        tools.add(tool.path("name").asText(tool.path("type").asText())));
                    assertTrue(tools.stream().noneMatch(List.of("shell", "exec_command", "view_image",
                        "tool_search", "web_search", "image_generation", "spawn_agent", "apply_patch",
                        "computer_use", "js_repl", "mcp", "write_stdin")::contains), tools.toString());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    /** 两个真实进程同时处于流式响应中，单独取消写作轮次后再释放设计轮次的最终事件。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void interruptsOnlyOneOfTwoRealCliProcesses() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        HttpServer server = stub(new LinkedBlockingQueue<>(), release);
        try (CodexClient writer = localClient(server, "writer", 1);
             CodexClient designer = localClient(server, "designer", 1)) {
            String threadA = writer.open(null, "");
            String threadB = designer.open(null, "");
            CompletableFuture<String> resultA = new CompletableFuture<>();
            CompletableFuture<String> resultB = new CompletableFuture<>();
            CompletableFuture<String> textA = new CompletableFuture<>();
            CompletableFuture<String> textB = new CompletableFuture<>();
            String turn = writer.start(threadA, "marker-writer", textA::complete, (s, c) -> resultA.complete(s));
            designer.start(threadB, "marker-designer", textB::complete, (s, c) -> resultB.complete(s));
            assertEquals("writer", textA.get(10, TimeUnit.SECONDS));
            assertEquals("designer", textB.get(10, TimeUnit.SECONDS));
            assertTrue(writer.busy() && designer.busy());
            writer.interrupt(threadA, turn);
            assertEquals("INTERRUPTED", resultA.get(10, TimeUnit.SECONDS));
            assertFalse(resultB.isDone());
            release.complete(null);
            assertEquals("COMPLETED", resultB.get(10, TimeUnit.SECONDS));
        } finally {
            release.complete(null);
            server.stop(0);
        }
    }

    /** 根据输入生成不同测试标记，通过 release 控制两条 SSE 流的结束时机。 */
    private HttpServer stub(LinkedBlockingQueue<JsonNode> requests, CompletableFuture<Void> release)
        throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(command -> Thread.ofVirtual().name("codex-local-sse").start(command));
        ObjectMapper json = new ObjectMapper();
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                JsonNode request = json.readTree(exchange.getRequestBody());
                requests.add(request);
                String input = request.path("input").toString();
                String answer = "local-answer";
                if (input.contains("marker-writer")) {
                    answer = "writer";
                } else if (input.contains("marker-designer")) {
                    answer = "designer";
                }
                String events = """
                    data: {"type":"response.created","response":{"id":"r1"}}

                    data: {"type":"response.output_item.added","item":\
                    {"type":"message","role":"assistant","id":"m1","content":[]}}

                    data: {"type":"response.output_text.delta","item_id":"m1","delta":"%s"}

                    """.formatted(answer);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(events.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                release.join();
                if (!"writer".equals(answer)) {
                    String finalEvents = """
                        data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant",\
                        "id":"m1","content":[{"type":"output_text","text":"%s"}]}}

                        data: {"type":"response.completed","response":{"id":"r1",\
                        "usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}

                        """.formatted(answer);
                    exchange.getResponseBody().write(finalEvents.getBytes(StandardCharsets.UTF_8));
                }
            }
        });
        server.start();
        return server;
    }

    /** 仅替换测试子进程的地址，生产配置不存在自定义模型服务地址的入口。 */
    private CodexClient localClient(HttpServer server, String agent, long generation) throws IOException {
        Path executable = Path.of(System.getProperty("codex.smoke.path"));
        Path home = Files.createDirectories(data.resolve(agent).resolve("codex-home"));
        Path workspace = Files.createDirectories(data.resolve(agent).resolve("workspace"));
        ProcessBuilder builder = CodexEngine.processBuilder(executable, home, workspace, "invalid-probe-only");
        String address = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        builder.command().replaceAll(arg -> arg.replace("https://api.openai.com/v1", address));
        assertTrue(builder.command().stream().anyMatch(arg -> arg.contains(address)));
        builder.environment().put("NO_PROXY", "127.0.0.1");
        return new CodexClient(agent, generation, home, workspace, builder.start());
    }
}
