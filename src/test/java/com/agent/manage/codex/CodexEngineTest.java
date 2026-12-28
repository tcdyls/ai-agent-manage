package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectCommands;
import com.agent.manage.project.ProjectService;
import com.agent.manage.project.ProjectTurn;
import com.agent.manage.skill.NativeSkillPolicy;
import com.agent.manage.task.TaskStore.Task;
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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 启动参数和实际握手检查，不执行模型调用。 */
class CodexEngineTest {
    @TempDir
    Path data;

    @Test
    void forbidsUnexpectedRoleAndPathTraversal() {
        CodexEngine engine = new CodexEngine(new PlatformProperties(data, Path.of("codex.exe"), ""));
        ApiException error = assertThrows(ApiException.class,
            () -> engine.open("../writer", null, "test", 1L, "", false));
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
        assertTrue(command.contains("skills.include_instructions=false"));
        assertTrue(command.contains("skills.bundled.enabled=false"));
    }

    /** 仅在指定真实程序时运行。占位凭据，创建临时线程后立即退出，不调用 turn/start。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void opensLocalThreadWithoutInference() {
        Path executable = Path.of(System.getProperty("codex.smoke.path"));
        CodexEngine engine = new CodexEngine(new PlatformProperties(data, executable, ""));
        try {
            String thread = engine.open("verify", null, "invalid-probe-only", 1L, "", false);
            assertFalse(thread.isBlank());
            assertEquals(thread, engine.open("verify", thread, "invalid-probe-only", 1L, "", false));
            String replacement = engine.open("verify", null, "invalid-probe-only", 2L, "", false);
            assertFalse(thread.equals(replacement));
        } finally {
            engine.closeAll();
        }
    }

    /** 从离线目录挑选两组合法参数，再从本机 Responses 请求核对临时覆盖和恢复。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void switchesModelsAndEffortsOnTheSameThread() throws Exception {
        LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
        HttpServer server = stub(requests, CompletableFuture.completedFuture(null));
        try {
            JsonNode catalog;
            try (CodexClient reader = localClient(server, "catalog", 1)) {
                catalog = reader.models();
            }
            assertTrue(requests.isEmpty(), "列举目录不应发送推理请求");
            record Choice(String model, String effort) { }
            List<Choice> choices = new ArrayList<>();
            for (JsonNode entry : catalog) {
                String model = entry.path("model").asText();
                if (entry.path("hidden").asBoolean() || model.isBlank()
                    || !choices.isEmpty() && choices.getFirst().model().equals(model)) {
                    continue;
                }
                for (JsonNode option : entry.path("supportedReasoningEfforts")) {
                    String effort = option.path("reasoningEffort").asText();
                    if (!effort.isBlank() && !"none".equals(effort)
                        && (choices.isEmpty() || !choices.getFirst().effort().equals(effort))) {
                        choices.add(new Choice(model, effort));
                        break;
                    }
                }
                if (choices.size() == 2) {
                    break;
                }
            }
            assertEquals(2, choices.size(), "本机目录需包含两个支持不同推理强度的可见模型");
            try (CodexClient client = localClient(server, "writer", 1)) {
                String thread = client.open(null, choices.getFirst().model(), false);
                for (Choice current : List.of(choices.getFirst(), choices.getLast(), choices.getFirst())) {
                    assertEquals(thread, client.open(thread, current.model(), false));
                    CompletableFuture<String> done = new CompletableFuture<>();
                    client.start(thread, "switch-model", ignored -> { }, (state, code) -> done.complete(state),
                        current.model(), current.effort(), null);
                    assertEquals("COMPLETED", done.get(30, TimeUnit.SECONDS));
                    JsonNode request = requests.remove();
                    assertEquals(current.model(), request.path("model").asText());
                    assertEquals(current.effort(), request.path("reasoning").path("effort").asText());
                    assertFalse(hasProjectTool(request));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    /** 本机模拟模型返回一次函数调用，由真实 CLI 分发，再从下一条输入核对工具结果。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void readsThroughTheProjectNamespaceInTheRealCli() throws Exception {
        Task task = mock(Task.class);
        when(task.projectId()).thenReturn("isolated");
        ProjectService projects = mock(ProjectService.class);
        when(projects.read("isolated", "sample.txt")).thenReturn("sample-from-bound-project");
        ProjectTurn tools = new ProjectTurn(task, projects, mock(ProjectCommands.class));
        LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
        HttpServer server = stub(requests, CompletableFuture.completedFuture(null));
        try (CodexClient client = localClient(server, "writer", 1)) {
            String thread = client.open(null, "", true);
            CompletableFuture<String> done = new CompletableFuture<>();
            client.start(thread, "marker-tool", ignored -> { }, (state, code) -> done.complete(state), null, null, tools);
            assertEquals("COMPLETED", done.get(30, TimeUnit.SECONDS));
            JsonNode initial = requests.remove();
            assertTrue(hasProjectTool(initial), () -> "请求未声明项目提案工具，类型 "
                + initial.findValuesAsText("type") + "，工具名 " + initial.findValuesAsText("name"));
            verify(projects).read("isolated", "sample.txt");
            assertTrue(requests.remove().path("input").toString().contains("sample-from-bound-project"));
            assertTrue(requests.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    /** 真 CLI 的本地 Responses 替身：验证无项目动态工具、恢复后的工具注册及独立匹配的上下文。 */
    @Test
    @EnabledIfSystemProperty(named = "codex.smoke.path", matches = ".+")
    void controlsPlatformSkillsAcrossRestartsAndIsolatesMatcher() throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        HttpServer server = stub(requests, CompletableFuture.completedFuture(null));
        try {
            Path fixture = Files.createDirectories(data.resolve("writer/codex-home/skills/p7-native-deny"))
                .resolve("SKILL.md");
            String original = "---\nname: p7-native-deny\ndescription: NATIVE-UNAUTHORIZED-DESCRIPTION\n---\nNATIVE-UNAUTHORIZED-BODY";
            Files.writeString(fixture, original);
            String thread = null;
            for (int pass = 0; pass < 2; pass++) {
                try (CodexClient client = localClient(server, "writer", pass)) {
                    thread = client.open(thread, "", false, true);
                    var done = new CompletableFuture<String>();
                    String marker = "skill-pass-" + pass;
                    client.start(thread, "$p7-native-deny " + marker, ignored -> {}, (state, code) -> done.complete(state),
                        null, null, params -> {
                            assertEquals("platform_skills", params.path("namespace").asText());
                            assertEquals("read_reference", params.path("tool").asText());
                            return "delivered-" + marker;
                        });
                    assertEquals("COMPLETED", done.get(30, TimeUnit.SECONDS));
                    JsonNode request = requests.remove();
                    assertFalse(hasProjectTool(request));
                    assertTrue(request.toString().contains("propose_script"));
                    assertFalse(request.toString().contains("skill-installer"));
                    assertFalse(request.toString().contains("NATIVE-UNAUTHORIZED"));
                    assertEquals(original, Files.readString(fixture));
                    assertTrue(requests.remove().path("input").toString().contains("delivered-" + marker));
                }
            }
            var temp = NativeSkillPolicy.temporary(data.resolve("writer"));
            try (temp; CodexClient matcher = localClient(server, "writer/matcher", 3, temp.path())) {
                String temporary = matcher.open(null, "", false);
                var done = new CompletableFuture<String>();
                matcher.start(temporary, "matcher-only", ignored -> {}, (state, code) -> done.complete(state));
                assertEquals("COMPLETED", done.get(30, TimeUnit.SECONDS));
                JsonNode matchRequest = requests.remove();
                assertTrue(matchRequest.path("input").toString().contains("matcher-only"));
                assertFalse(matchRequest.toString().contains("skill-pass-"));
                assertFalse(matchRequest.toString().contains("propose_script"));
                assertTrue(matchRequest.path("text").toString().contains("skillIds"));
                assertTrue(requests.isEmpty());
            }
            assertFalse(Files.exists(temp.path()));
        } finally {
            server.stop(0);
        }
    }

    /** CLI 可将扩展命名空间放进 additional_tools 输入项，不能只检查顶层工具。 */
    private boolean hasProjectTool(JsonNode request) {
        if (request.path("tools").toString().contains("propose_file")) {
            return true;
        }
        for (JsonNode item : request.path("input")) {
            if ("additional_tools".equals(item.path("type").asText()) && item.toString().contains("propose_file")) {
                return true;
            }
        }
        return false;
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

    @Test
    void refusesLinkedProfileBeforeLaunchingCodex() throws Exception {
        Path profile = Files.createDirectories(data.resolve("agents/writer/codex-home"));
        Path other = Files.writeString(data.resolve("unrelated.toml"), "preserve");
        Files.createLink(profile.resolve("config.toml"), other);
        var engine = new CodexEngine(new PlatformProperties(data, Path.of("unused.exe"), ""));
        assertEquals("UNSAFE_THREAD", assertThrows(ApiException.class,
            () -> engine.open("writer", null, "unused", 1, "", false)).code());
        assertEquals("preserve", Files.readString(other));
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
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                boolean skill = input.contains("skill-pass-");
                if ((input.contains("marker-tool") || skill) && requests.size() == 1) {
                    String suffix = input.contains("skill-pass-1") ? "2" : "1";
                    Map<String, String> call = Map.of("id", "fc" + suffix, "type", "function_call", "call_id", "call" + suffix,
                        "namespace", skill ? "platform_skills" : "project", "name", skill ? "read_reference" : "read_file", "arguments",
                        json.writeValueAsString(Map.of("path", "sample.txt")));
                    String events = """
                        data: {"type":"response.created","response":{"id":"r0"}}

                        data: {"type":"response.output_item.added","item":%1$s}

                        data: {"type":"response.output_item.done","item":%1$s}

                        data: {"type":"response.completed","response":{"id":"r0",\
                        "usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}

                        """.formatted(json.writeValueAsString(call));
                    exchange.getResponseBody().write(events.getBytes(StandardCharsets.UTF_8));
                    return;
                }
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
        return localClient(server, agent, generation, data.resolve(agent));
    }

    private CodexClient localClient(HttpServer server, String agent, long generation, Path root) throws IOException {
        Path executable = Path.of(System.getProperty("codex.smoke.path"));
        Path home = Files.createDirectories(root.resolve("codex-home"));
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        ProcessBuilder builder = CodexEngine.processBuilder(executable, home, workspace, "invalid-probe-only");
        String address = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        builder.command().replaceAll(arg -> arg.replace("https://api.openai.com/v1", address));
        assertTrue(builder.command().stream().anyMatch(arg -> arg.contains(address)));
        builder.environment().put("NO_PROXY", "127.0.0.1");
        return new CodexClient(agent, generation, home, workspace, builder.start());
    }
}
