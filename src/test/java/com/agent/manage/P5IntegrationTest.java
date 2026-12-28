package com.agent.manage;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.codex.TurnTools;
import com.agent.manage.skill.SkillTurn;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.AfterEach;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 本机随机端口、独立 SQLite 和项目目录。仅替代外部授权与模型，HTTP、队列与审批均走应用真实逻辑。 */
@EnabledIfSystemProperty(named = "p5.report.dir", matches = ".+")
class P5IntegrationTest {
    private final Path report = Path.of(System.getProperty("p5.report.dir"));
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final Set<String> verified = ConcurrentHashMap.newKeySet();
    private final Map<String, String> failures = new ConcurrentHashMap<>();
    private final AtomicReference<String> nextProjectAction = new AtomicReference<>();
    private int number;
    private int port;
    private ConfigurableApplicationContext application;
    private final CodexEngine engine = mock(CodexEngine.class);
    private final AuthService auth = mock(AuthService.class);

    @AfterEach
    void close() {
        if (application != null) {
            application.close();
        }
        http.close();
    }

    @BeforeEach
    void isolateProviders() throws Exception {
        when(auth.status()).thenAnswer(call -> Map.of("loggedIn", true, "planAuthorized", true,
            "modelVerified", !verified.isEmpty(), "status", verified.isEmpty() ? "UNVERIFIED" : "READY"));
        when(auth.lease(true)).thenReturn(new AuthService.Lease("test", 0));
        when(auth.lease(eq(false), anyString())).thenAnswer(call -> {
            if (!verified.contains(call.getArgument(1, String.class))) {
                throw new ApiException(409, "UNVERIFIED", "请先验证模型");
            }
            return new AuthService.Lease("test", 0);
        });
        when(auth.verifiedModels()).thenAnswer(call -> Set.copyOf(verified));
        when(auth.isVerified(anyString())).thenAnswer(call -> verified.contains(call.getArgument(0, String.class)));
        when(auth.modelFailure(anyString())).thenAnswer(call -> failures.get(call.getArgument(0, String.class)));
        doAnswer(call -> {
            failures.put(call.getArgument(2, String.class), "UNAVAILABLE");
            return null;
        }).when(auth).rejected(anyLong(), eq("MODEL_UNAVAILABLE"), anyString());
        doAnswer(call -> verified.add(call.getArgument(1, String.class))).when(auth).verified(anyLong(), anyString());
        when(engine.models(anyString(), anyLong())).thenReturn(json.readTree("""
            [{"id":"a","model":"alpha","isDefault":true,"defaultReasoningEffort":"medium",
              "supportedReasoningEfforts":[{"reasoningEffort":"medium"},{"reasoningEffort":"high"}]},
             {"id":"b","model":"beta","defaultReasoningEffort":"low",
              "supportedReasoningEfforts":[{"reasoningEffort":"low"}]},
             {"model":"plain","hidden":true,"supportedReasoningEfforts":[],"inputModalities":["text"]},
             {"model":"denied","hidden":true,"defaultReasoningEffort":"low"},
             {"model":"image-only","inputModalities":["image"]}]
            """));
        when(engine.open(anyString(), any(), anyString(), anyLong(), anyString(), anyBoolean())).thenAnswer(call ->
            call.getArgument(1) == null ? UUID.randomUUID().toString() : call.getArgument(1));
        when(engine.start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String input = call.getArgument(2);
            Consumer<String> delta = call.getArgument(3);
            BiConsumer<String, String> finish = call.getArgument(4);
            TurnTools project = call.getArgument(7);
            if ("verify".equals(call.getArgument(0))) {
                if ("denied".equals(call.getArgument(5))) {
                    finish.accept("FAILED", "MODEL_UNAVAILABLE");
                    return UUID.randomUUID().toString();
                }
                delta.accept(input.substring(input.indexOf("P0-")));
            } else if (project == null || project instanceof SkillTurn skill && !skill.hasProject()) {
                delta.accept("无项目");
            } else {
                // 多轮操作测试显式指定下一轮提案，避免把已确认的上轮材料误当新指令。
                String next = nextProjectAction.getAndSet(null);
                if (next != null) {
                    input = next;
                }
                Map<String, Object> args = new LinkedHashMap<>();
                String tool = "read_file";
                if (input.endsWith("修改") || input.endsWith("命令") || input.endsWith("文件组")) {
                    args.put("reason", "核对操作");
                    args.put("impact", "仅本次操作");
                    args.put("verification", "核对返回结果");
                    if (input.endsWith("命令")) {
                        tool = "propose_command";
                        args.put("command", List.of("java", "--version"));
                    } else if (input.endsWith("文件组")) {
                        tool = "propose_changes";
                        args.put("changes", List.of(
                            Map.of("path", "Demo.java", "mode", "REPLACE", "oldText", "Changed", "content", "Updated"),
                            Map.of("path", "Extra.java", "mode", "CREATE", "oldText", "", "content", "class Extra {}")));
                    } else {
                        tool = "propose_file";
                        args.put("content", "class Changed {}");
                    }
                }
                if ("propose_file".equals(tool) || "read_file".equals(tool)) {
                    args.put("path", "Demo.java");
                }
                delta.accept(project.call(json.valueToTree(Map.of("namespace", "project", "tool", tool, "arguments", args))));
            }
            finish.accept("COMPLETED", null);
            return UUID.randomUUID().toString();
        });
        // 独立启动真实后端；两个边界依赖在容器创建业务服务前替换，不读取日常账号。
        Files.createDirectories(report);
        var runner = new SpringApplication(AgentManageApplication.class);
        runner.addInitializers(context -> context.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("authService", auth);
            factory.registerSingleton("codexEngine", engine);
        }));
        application = runner.run("--server.port=0", "--server.address=127.0.0.1",
            "--platform.data-dir=" + report.resolve("platform"), "--logging.file.name=" + report.resolve("platform.log"));
        port = application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        assertSame(engine, application.getBean(CodexEngine.class));
        assertSame(auth, application.getBean(AuthService.class));
    }

    /** 保留每次实际调用，包括负例和完整响应。测试不使用真实令牌。 */
    private JsonNode call(String method, String path, Object body, String role, int status) throws Exception {
        String url = "http://127.0.0.1:" + port + "/api" + path;
        String data = body == null ? "" : json.writeValueAsString(body);
        var headers = new LinkedHashMap<String, String>();
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "P6-Integration");
        if (role != null) {
            headers.put("X-Agent-Id", role);
        }
        if (body != null) {
            headers.put("Content-Type", "application/json");
        }
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(3));
        headers.forEach(builder::header);
        String stem = "%03d".formatted(++number);
        String curl = "curl --request " + method + " --url '" + url + "'";
        for (var header : headers.entrySet()) {
            curl += " --header '" + header.getKey() + ": " + header.getValue() + "'";
        }
        if (body != null) {
            curl += " --data-raw '" + data.replace("'", "'\\''") + "'";
        }
        Files.writeString(report.resolve(stem + ".curl.txt"), curl + "\n");
        Files.writeString(report.resolve(stem + ".request.txt"), data);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("method", method);
        metadata.put("url", url);
        metadata.put("headers", headers);
        metadata.put("expected", status);
        Path info = report.resolve(stem + ".meta.json");
        // 先保存请求。传输超时并不意味着接口未执行，不能重发或伪造 HTTP 状态和响应。
        HttpResponse<String> response;
        try {
            response = http.send(builder.method(method, HttpRequest.BodyPublishers.ofString(data)).build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        } catch (java.io.IOException | InterruptedException error) {
            metadata.put("status", null);
            metadata.put("transportError", error.getClass().getSimpleName());
            json.writerWithDefaultPrettyPrinter().writeValue(info.toFile(), metadata);
            throw error;
        }
        Files.writeString(report.resolve(stem + ".response.json"), response.body());
        metadata.put("status", response.statusCode());
        metadata.put("responseHeaders", response.headers().map());
        json.writerWithDefaultPrettyPrinter().writeValue(info.toFile(), metadata);
        assertEquals(status, response.statusCode(), () -> path + " " + response.body());
        return json.readTree(response.body());
    }

    private JsonNode submit(String conversation, String input, Map<String, String> options, String state) throws Exception {
        Map<String, String> body = new LinkedHashMap<>(options);
        body.put("input", input);
        String task = call("POST", "/conversations/" + conversation + "/tasks", body, "writer", 200).get("id").asText();
        return awaitTask(task, state);
    }

    private JsonNode awaitTask(String task, String state) throws Exception {
        // 给命令自身的超时与后续结算留出时间，避免把 SAVING 当成终态。
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        long interval = 250;
        while (true) {
            Thread.sleep(interval);
            interval = Math.min(2000, interval * 2);
            JsonNode value = call("GET", "/tasks/" + task, null, "writer", 200);
            String actual = value.path("status").asText();
            if (!Set.of("RUNNING", "QUEUED", "SAVING").contains(actual) || System.nanoTime() >= deadline) {
                assertEquals(state, actual, value::toString);
                return value;
            }
        }
    }

    /** 一个模拟拒绝不妨碍下一项完成，不支持文本或目录外的模型不能部分受理。 */
    private void verifySelectedModels() throws Exception {
        String batch = "/models/verify-batch";
        call("POST", batch, Map.of("models", List.of("alpha", "unknown")), null, 400);
        call("POST", batch, Map.of("models", List.of("alpha", "alpha")), null, 400);
        call("POST", batch, Map.of("models", List.of("alpha", "image-only")), null, 400);
        call("GET", "/models/verification-jobs/missing", null, null, 404);
        JsonNode job = call("POST", batch, Map.of("models", List.of("denied", "plain")), null, 202);
        String path = "/models/verification-jobs/" + job.get("id").asText();
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (job.path("finishedAt").isNull() && System.nanoTime() < deadline) {
            Thread.sleep(250);
            job = call("GET", path, null, null, 200);
        }
        assertEquals("COMPLETED", job.path("status").asText(), job.toString());
        assertEquals("UNAVAILABLE", job.at("/items/0/status").asText());
        assertEquals("AVAILABLE", job.at("/items/1/status").asText());
        assertEquals(Set.of("alpha", "beta", "plain"), verified);
        JsonNode list = call("GET", "/models", null, null, 200);
        assertEquals("AVAILABLE", list.at("/2/availability").asText());
        assertEquals("UNAVAILABLE", list.at("/3/availability").asText());
    }

    /** 同一任务的第二个提案仍需独立批准，文件审批不能代替命令审批。 */
    private void approveChangeSet(String conversation, Path file) throws Exception {
        var pending = submit(conversation, "文件组", Map.of(), "WAITING_APPROVAL");
        String task = pending.get("id").asText();
        String approvalId = pending.get("approvalId").asText();
        String path = "/tasks/" + task;
        Path extra = file.resolveSibling("Extra.java");
        var preview = call("GET", "/approvals/" + approvalId, null, "writer", 200);
        assertEquals(2, preview.at("/projectOperation/changes").size());
        assertEquals("class Changed {}", Files.readString(file));
        assertFalse(Files.exists(extra));
        call("GET", path + "/changes", null, "designer", 404);
        nextProjectAction.set("命令");
        call("POST", "/approvals/" + approvalId + "/approve", Map.of("version", 1, "autoContinue", true), "writer", 200);
        var next = awaitTask(task, "WAITING_APPROVAL");
        assertEquals("class Updated {}", Files.readString(file));
        assertEquals("class Extra {}", Files.readString(extra));
        String nextId = next.get("approvalId").asText();
        assertNotEquals(approvalId, nextId);
        assertEquals(2, call("GET", path + "/changes", null, "writer", 200).size());
        assertEquals(2, call("GET", path + "/operations", null, "writer", 200).size());
        assertEquals(0, call("GET", "/command-executions?taskId=" + task, null, "writer", 200).get("total").asInt());
        var proposal = call("GET", "/approvals/" + nextId, null, "writer", 200);
        assertEquals("PROJECT_COMMAND", proposal.path("deliveryType").asText());
        call("POST", "/approvals/" + nextId + "/reject",
            Map.of("version", proposal.get("version").asInt()), "writer", 200);
    }

    /** 命令执行是异步的。等待任务结束后再查执行记录和日志，同时验证重复批准不产生第二条命令。 */
    private void checkCommand(String projectId, String task, String approvalId) throws Exception {
        String approval = "/approvals/" + approvalId;
        var version = Map.of("version", 1);
        call("POST", approval + "/approve", version, "writer", 200);
        awaitTask(task, "COMPLETED");
        var result = call("GET", approval, null, "writer", 200).get("executionResult");
        assertEquals(0, result.get("exitCode").asInt());
        assertEquals(result, call("POST", approval + "/approve", version, "writer", 200).get("executionResult"));
        String list = "/command-executions?taskId=" + task + "&projectId=" + projectId + "&page=1&pageSize=20";
        var page = call("GET", list, null, "writer", 200);
        assertEquals(1, page.get("total").asInt());
        assertEquals("SUCCEEDED", page.at("/items/0/status").asText());
        String execution = "/command-executions/" + page.at("/items/0/id").asText();
        assertEquals(approvalId, call("GET", execution, null, "writer", 200).get("approvalId").asText());
        call("GET", execution, null, "designer", 404);
        String logs = execution + "/logs?cursor=0&limit=4096";
        assertFalse(call("GET", logs, null, "writer", 200).path("text").asText().isBlank());
        call("GET", logs, null, "designer", 404);
        assertEquals("COMMAND_FINISHED", call("POST", execution + "/cancel", null, "writer", 409).path("code").asText());
    }

    private void previewDirectCommand(String project, String conversation) throws Exception {
        call("GET", project + "/capabilities", null, "writer", 200);
        assertEquals("GIT_STATUS_NOT_FOUND",
            call("GET", project + "/git/status", null, "writer", 404).path("code").asText());
        var body = new LinkedHashMap<String, Object>();
        body.put("conversationId", conversation);
        body.put("command", List.of("java", "unsupported"));
        body.put("reason", "查看本机 Java 版本");
        body.put("impact", "仅查询版本");
        body.put("verification", "检查退出码与版本号");
        assertEquals("COMMAND_NOT_ALLOWED", call("POST", project + "/commands/preview", body, "writer", 400)
            .path("code").asText());
        body.put("command", List.of("java", "--version"));
        var approval = call("POST", project + "/commands/preview", body, "writer", 200);
        assertEquals("PENDING", approval.path("status").asText());
        call("POST", "/approvals/" + approval.get("id").asText() + "/reject",
            Map.of("version", approval.get("version").asInt()), "writer", 200);
        assertEquals(0, call("GET", "/command-executions?taskId=" + approval.get("taskId").asText(),
            null, "writer", 200).get("total").asInt());
        // 只在本批次的样例目录创建空仓库。GET 状态只能取此前明确批准的结果。
        Path git = Files.createDirectory(report.resolve("one/.git"));
        Files.createDirectories(git.resolve("refs/heads"));
        Files.createDirectory(git.resolve("objects"));
        Files.writeString(git.resolve("HEAD"), "ref: refs/heads/main\n");
        body.put("reason", "查看临时仓库状态");
        body.put("impact", "只查看当前未跟踪的文件");
        body.put("verification", "确认包含 Demo.java");
        body.put("command", List.of("git", "status", "--short"));
        var status = call("POST", project + "/commands/preview", body, "writer", 200);
        String id = status.path("id").asText();
        String approve = "/approvals/" + id + "/approve";
        call("POST", approve, Map.of("version", 1, "autoContinue", true), "writer", 409);
        call("POST", approve, Map.of("version", 1), "writer", 200);
        awaitTask(status.get("taskId").asText(), "COMPLETED");
        var latest = call("GET", project + "/git/status", null, "writer", 200);
        assertEquals(id, latest.path("approvalId").asText());
        String uri = "/command-executions/" + latest.get("id").asText() + "/logs?cursor=0&limit=4096";
        String output = call("GET", uri, null, "writer", 200).path("text").asText();
        assertTrue(output.contains("Demo.java"));
        assertFalse(output.contains(".env"));
        call("GET", project + "/git/status", null, "designer", 404);
        if (System.getProperty("p6.maven.probe") != null) {
            approveOfflineBuild(project, conversation);
        }
    }

    /** 显式隔离验收时，通过 HTTP 授权一次离线构建。测试项目和副本都在本批次报告目录内。 */
    private void approveOfflineBuild(String project, String conversation) throws Exception {
        Path root = report.resolve("one");
        Files.writeString(root.resolve("pom.xml"), """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>approval</artifactId><version>1</version>
            </project>
            """);
        var input = new LinkedHashMap<String, Object>();
        input.put("conversationId", conversation);
        input.put("reason", "隔离验证 Maven 项目");
        input.put("impact", "离线构建临时副本");
        input.put("verification", "检查退出码和构建结果");
        input.put("command", List.of("mvn", "deploy"));
        String preview = project + "/commands/preview";
        call("POST", preview, input, "writer", 400);
        input.put("command", List.of("mvn", "validate"));
        JsonNode request = call("POST", preview, input, "writer", 200);
        String approval = "/approvals/" + request.get("id").asText();
        String query = "/command-executions?taskId=" + request.get("taskId").asText();
        assertEquals(0, call("GET", query, null, "writer", 200).path("total").asInt());
        call("POST", approval + "/approve", Map.of("version", 1), "writer", 200);
        long deadline = System.nanoTime() + Duration.ofMinutes(8).toNanos();
        JsonNode execution;
        do {
            Thread.sleep(5000);
            execution = call("GET", query, null, "writer", 200).at("/items/0");
        } while (Set.of("QUEUED", "RUNNING").contains(execution.path("status").asText())
            && System.nanoTime() < deadline);
        assertEquals("SUCCEEDED", execution.path("status").asText(), execution::toString);
        JsonNode result = call("GET", approval, null, "writer", 200).get("executionResult");
        assertEquals(0, result.get("exitCode").asInt());
        assertTrue(result.get("output").asText().contains("BUILD SUCCESS"));
        assertTrue(result.get("artifactDirectory").asText().startsWith("build-"));
        assertFalse(Files.exists(root.resolve("target")));
    }

    @Test
    void projectAndModelLifecycle() throws Exception {
        Path a = Files.createDirectories(report.resolve("one"));
        Path b = Files.createDirectories(report.resolve("two"));
        Path file = Files.writeString(a.resolve("Demo.java"), "class One {}");
        Files.writeString(b.resolve("Demo.java"), "class Two {}");
        Files.writeString(a.resolve(".env"), "fixture");
        var first = Map.of("name", "甲", "rootPath", a.toString());
        String id = call("POST", "/projects", first, null, 200).get("id").asText();
        String other = call("POST", "/projects", Map.of("name", "乙", "rootPath", b.toString()), null, 200).get("id").asText();
        call("POST", "/projects", first, null, 409);
        call("POST", "/projects", Map.of("name", "失效", "rootPath", a.resolve("missing").toString()), null, 400);
        call("GET", "/projects", null, null, 200);
        String project = "/projects/" + id;
        call("GET", project, null, null, 200);
        call("PUT", project, Map.of("name", "甲一"), null, 200);
        assertFalse(call("GET", project + "/files?path=.", null, null, 200).toString().contains(".env"));
        call("GET", project + "/files?path=..", null, null, 403);
        JsonNode catalog = call("GET", "/models", null, null, 200);
        assertEquals(5, catalog.size());
        assertTrue(catalog.at("/2/hidden").asBoolean());
        assertFalse(catalog.at("/2/supportsReasoningEffort").asBoolean(true));
        assertEquals("UNSUPPORTED_INPUT", catalog.at("/4/availability").asText());
        call("POST", "/models/refresh", null, null, 200);
        assertTrue(verified.isEmpty());
        call("POST", "/auth/verify", null, null, 200);
        var alpha = Map.of("model", "alpha", "reasoningEffort", "high");
        var beta = Map.of("model", "beta", "reasoningEffort", "low");
        call("PUT", "/model-settings", alpha, null, 200);
        call("GET", "/model-settings", null, null, 200);
        call("PUT", "/agents/writer/model-settings", beta, null, 200);
        call("GET", "/agents/writer/model-settings", null, null, 200);
        String conversation = call("POST", "/agents/writer/conversations", Map.of("title", "项目 A",
            "projectId", id, "model", "alpha", "reasoningEffort", "medium"), null, 200).get("id").asText();
        String second = call("POST", "/agents/writer/conversations",
            Map.of("title", "项目 B", "projectId", other), null, 200).get("id").asText();
        String chat = "/conversations/" + conversation;
        call("GET", chat + "/model-settings", null, "designer", 404);
        call("GET", chat + "/model-settings", null, "writer", 200);
        call("PUT", chat + "/model-settings", alpha, "writer", 200);
        assertEquals(1, call("GET", "/agents/writer/conversations?projectId=" + id, null, null, 200).size());
        call("POST", chat + "/tasks", Map.of("input", "尚未验证", "model", "beta"), "writer", 409);
        call("POST", "/models/verify", beta, null, 200);
        for (var entry : call("GET", "/models", null, null, 200)) {
            assertEquals(Set.of("alpha", "beta").contains(entry.get("model").asText()), entry.path("verified").asBoolean());
        }
        verifySelectedModels();
        call("POST", chat + "/tasks", Map.of("input", "非法", "model", "beta", "reasoningEffort", "high"), "writer", 400);
        call("POST", chat + "/tasks", Map.of("input", "非法", "model", "plain", "reasoningEffort", "high"), "writer", 400);
        call("POST", chat + "/tasks", Map.of("input", "非法", "model", "image-only"), "writer", 400);
        var read = submit(conversation, "读取", beta, "COMPLETED");
        assertEquals("beta", read.get("model").asText());
        assertEquals("low", read.get("reasoningEffort").asText());
        assertTrue(call("GET", "/tasks/" + read.get("id").asText() + "/result", null, "writer", 200)
            .get("output").asText().contains("One"));
        var plain = submit(conversation, "读取", Map.of("model", "plain"), "COMPLETED");
        assertEquals("plain", plain.get("model").asText());
        assertTrue(plain.path("reasoningEffort").isNull());
        var readB = submit(second, "读取", Map.of(), "COMPLETED");
        assertTrue(call("GET", "/tasks/" + readB.get("id").asText() + "/result", null, "writer", 200)
            .get("output").asText().contains("Two"));
        var pending = submit(conversation, "修改", Map.of(), "WAITING_APPROVAL");
        assertEquals("alpha", pending.get("model").asText());
        assertEquals("high", pending.get("reasoningEffort").asText());
        assertEquals("class One {}", Files.readString(file));
        String approval = "/approvals/" + pending.get("approvalId").asText();
        var version = Map.of("version", 1);
        assertTrue(call("GET", approval, null, "writer", 200).path("projectOperation").path("change").has("diff"));
        call("DELETE", project, null, null, 409);
        call("POST", approval + "/reject", version, "writer", 200);
        assertEquals("class One {}", Files.readString(file));
        pending = submit(conversation, "修改", Map.of(), "WAITING_APPROVAL");
        approval = "/approvals/" + pending.get("approvalId").asText();
        Files.writeString(file, "class External {}");
        assertEquals("PROJECT_FILE_CHANGED", call("POST", approval + "/approve", version, "writer", 200)
            .path("errorCode").asText());
        assertEquals("class External {}", Files.readString(file));
        pending = submit(conversation, "修改", Map.of(), "WAITING_APPROVAL");
        call("POST", "/approvals/" + pending.get("approvalId").asText() + "/approve", version, "writer", 200);
        assertEquals("class Changed {}", Files.readString(file));
        pending = submit(conversation, "命令", Map.of(), "WAITING_APPROVAL");
        String task = pending.get("id").asText();
        String approvalId = pending.get("approvalId").asText();
        checkCommand(id, task, approvalId);
        nextProjectAction.set("读取");
        JsonNode continued = call("POST", "/tasks/" + task + "/continue", Map.of("approvalId", approvalId), "writer", 200);
        assertEquals(task, continued.get("id").asText());
        awaitTask(task, "COMPLETED");
        previewDirectCommand(project, conversation);
        approveChangeSet(conversation, file);
        call("GET", "/tasks", null, null, 200);
        call("DELETE", project, null, null, 204);
        assertTrue(Files.exists(file));
        call("POST", chat + "/tasks", Map.of("input", "已移除"), "writer", 404);
    }
}
