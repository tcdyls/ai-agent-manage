package com.agent.manage.skill;

import com.agent.manage.AgentManageApplication;
import com.agent.manage.project.WindowsSandbox;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.codex.TurnTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.zip.ZipInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 独立数据库与真实随机 HTTP 端口。管理接口使用原服务，模型相关用例才替换授权和 Codex 传输。 */
@EnabledIfSystemProperty(named = "p7.report.dir", matches = ".+")
class P7IntegrationTest {
    private static final String A = "writer";
    private static final String B = "designer";
    private static final String PUB = "/skills/public";
    private static final String PVT = "/skills/private";
    private static final String VIEW = "/skills/effective";
    private static final Map<String,String> REVIEW = Map.of("X-Skill-Review", "1");
    private final Path evidence = Path.of(System.getProperty("p7.report.dir"));
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final AtomicInteger sequence = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper();
    private ConfigurableApplicationContext app;
    private Path run;
    private String url;
    private String conversation;
    private volatile String match;
    private volatile String prompt;
    private volatile Map<String,Object> proposal;
    private volatile String read;
    private final AtomicInteger executions = new AtomicInteger();
    private volatile String simulated = "success";

    private java.io.InputStream stream;
    private Thread streamReader;

    /** 保留握手元数据及连接期间完整 SSE 字节，断开后仍按各资源 GET 核对状态。 */
    private void subscribe() throws Exception {
        String endpoint = url + "/events";
        String curl = "curl --request GET --url '" + endpoint
            + "' --header 'Accept: text/event-stream' --header 'User-Agent: P7-Integration'";
        Files.writeString(run.resolve("events.curl.txt"), curl + "\n");
        Files.writeString(run.resolve("events.request.txt"), "");
        var req = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(60))
            .header("Accept","text/event-stream").header("User-Agent","P7-Integration").GET().build();
        var response = http.send(req,HttpResponse.BodyHandlers.ofInputStream());
        json.writeValue(run.resolve("events.meta.json").toFile(), Map.of("method","GET","url",endpoint,
            "status",response.statusCode(),"expected",200,"headers",Map.of("Accept","text/event-stream","User-Agent","P7-Integration"),
            "responseHeaders",response.headers().map()));
        assertEquals(200,response.statusCode());
        stream = response.body();
        streamReader = Thread.ofVirtual().start(() -> {
            try (var out = Files.newOutputStream(run.resolve("events.response.sse"))) {
                stream.transferTo(out);
            } catch (java.io.IOException disconnected) {
                // 主动关闭后终止阻塞读取，断开前已收到的字节仍保留在文件中。
            }
        });
    }

    private void disconnect(String... events) throws Exception {
        stream.close();
        streamReader.join(5000);
        assertFalse(streamReader.isAlive());
        String captured = Files.readString(run.resolve("events.response.sse"));
        for (String event : events) {
            assertTrue(captured.contains("event:" + event),event);
        }
        for (var block : captured.split("\n\n")) {
            if (block.startsWith("event:skill.") || block.startsWith("event:task.skills.")) {
                String payload = block.substring(block.indexOf("data:"));
                assertFalse(payload.contains("private-marker") || payload.contains("scripts/") || payload.contains("execution.log")
                    || payload.contains("externalPath") || payload.contains("arguments") || payload.contains("script-files"));
            }
        }
    }

    @AfterEach
    void close() throws Exception {
        if (stream != null) {
            stream.close();
        }
        if (app != null) {
            app.close();
        }
        http.close();
    }

    private void start(String name, boolean simulateModel) throws Exception {
        run = Files.createDirectories(evidence.resolve(name));
        var spring = new SpringApplication(AgentManageApplication.class);
        if (simulateModel) {
            var auth = mock(AuthService.class);
            var engine = mock(CodexEngine.class);
            when(auth.lease(true)).thenReturn(new AuthService.Lease("test", 0));
            when(auth.lease(anyBoolean(), anyString())).thenReturn(new AuthService.Lease("test", 0));
            when(auth.isVerified("alpha")).thenReturn(true);
            when(auth.verifiedModels()).thenReturn(Set.of("alpha"));
            when(auth.status()).thenReturn(Map.of("loggedIn", true, "planAuthorized", true, "status", "READY", "modelVerified", true));
            when(engine.models(anyString(), anyLong())).thenReturn(json.readTree("""
                [{"id":"alpha","model":"alpha","isDefault":true,"defaultReasoningEffort":"medium",
                  "supportedReasoningEfforts":[{"reasoningEffort":"medium"}]}]
                """));
            when(engine.open(anyString(), any(), anyString(), anyLong(), anyString(), anyBoolean())).thenAnswer(call ->
                call.getArgument(1) == null ? UUID.randomUUID().toString() : call.getArgument(1));
            when(engine.match(anyString(), anyString(), anyLong(), any(), any(), anyString())).thenAnswer(call -> {
                assertFalse(call.getArgument(5, String.class).contains("private-marker"));
                return json.writeValueAsString(Map.of("skillIds", match == null ? List.of() : List.of(match)));
            });
            when(engine.start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
                prompt = call.getArgument(2);
                Consumer<String> delta = call.getArgument(3);
                BiConsumer<String,String> finish = call.getArgument(4);
                TurnTools tools = call.getArgument(7);
                if (tools != null) {
                    tools.started();
                    if (read != null) {
                        assertTrue(tools.call(json.valueToTree(Map.of("namespace","platform_skills","tool","read_reference",
                            "arguments", Map.of("skillId",read,"path","references/format.md","start",0)))).contains("ref-marker"));
                        tools.delivered();
                        read = null;
                    }
                    if (proposal != null) {
                        var current = proposal;
                        proposal = null;
                        String tool = current.containsKey("action") ? "propose_change" : "propose_script";
                        tools.call(json.valueToTree(Map.of("namespace","platform_skills","tool",tool,"arguments",current)));
                        tools.delivered();
                    }
                }
                delta.accept("test completion");
                finish.accept("COMPLETED", null);
                return UUID.randomUUID().toString();
            });
            var runner = mock(SkillScriptRunner.class);
            when(runner.runtime(anyString())).thenReturn(new SkillScriptRunner.Runtime("PYTHON",run.resolve("stub.exe"),"1".repeat(64)));
            when(runner.execute(any(),any(),any(),any(),anyString(),anyList(),anyInt(),any(),any())).thenAnswer(call -> {
                executions.incrementAndGet();
                Consumer<byte[]> output = call.getArgument(8);
                output.accept("执行替身记录\\n".getBytes(UTF_8));
                if ("wait".equals(simulated)) {
                    java.util.function.BooleanSupplier stop = call.getArgument(7);
                    for (int i = 0; i < 300 && !stop.getAsBoolean(); i++) {
                        Thread.sleep(20);
                    }
                    return new WindowsSandbox.Exit(1,false,true);
                }
                if ("failure".equals(simulated)) {
                    return new WindowsSandbox.Exit(2,false,false);
                }
                if ("timeout".equals(simulated)) {
                    return new WindowsSandbox.Exit(1,true,false);
                }
                Path out = Files.createDirectories(call.getArgument(0, Path.class).resolve("outputs"));
                Files.writeString(out.resolve("weekly.md"),"test output");
                return new WindowsSandbox.Exit(0,false,false);
            });
            spring.addInitializers(context -> context.addBeanFactoryPostProcessor(factory -> {
                if (name.equals("runner-double")) {
                    factory.registerSingleton("skillScriptRunner", runner);
                }
                factory.registerSingleton("authService", auth);
                factory.registerSingleton("codexEngine", engine);
            }));
        }
        app = spring.run("--server.port=0", "--server.address=127.0.0.1", "--spring.lifecycle.timeout-per-shutdown-phase=2s",
            "--platform.data-dir=" + run.resolve("platform"),
            "--logging.file.name=" + run.resolve("server.log"));
        url = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + "/api";
    }

    private JsonNode get(String path, String role) throws Exception {
        return call("GET", path, role, null, 200);
    }

    private JsonNode post(String path, String role, Object body) throws Exception {
        return call("POST", path, role, body, 200);
    }

    private JsonNode call(String method, String path, String role, Object body, int status) throws Exception {
        return call(method, path, role, body, status, Map.of());
    }

    /** 每次请求独立编号。只脱敏授权确认标识，失败响应、二进制和原始请求均保留。 */
    private JsonNode call(String method, String path, String role, Object body, int status,
                          Map<String,String> extra) throws Exception {
        String data = body == null ? "" : json.writeValueAsString(body);
        var headers = new LinkedHashMap<>(extra);
        headers.put("Accept","*/*");
        headers.put("User-Agent","P7-Integration");
        if (role != null) {
            headers.put("X-Agent-Id", role);
        }
        if (body != null) {
            headers.put("Content-Type", "application/json");
        }
        String address = url + path;
        var builder = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(100));
        headers.forEach(builder::header);
        headers.computeIfPresent("X-Deletion-Token", (k,v) -> "REDACTED");
        var meta = new LinkedHashMap<String,Object>();
        meta.put("method", method);
        meta.put("url", address);
        meta.put("headers", headers);
        meta.put("expected", status);
        String stem = "%04d".formatted(sequence.incrementAndGet());
        String curl = "curl --request " + method + " --url '" + address + "'";
        for (var header : headers.entrySet()) {
            curl += " --header '" + header.getKey() + ": " + header.getValue() + "'";
        }
        if (body != null) {
            curl += " --data-raw '" + data.replace("'", "'\\''") + "'";
        }
        Files.writeString(run.resolve(stem + ".curl.txt"), curl + "\n");
        Files.writeString(run.resolve(stem + ".request.txt"), data);
        HttpResponse<byte[]> response;
        try {
            response = http.send(builder.method(method, HttpRequest.BodyPublishers.ofString(data)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception failure) {
            meta.put("transportError", failure.getClass().getSimpleName());
            throw failure;
        } finally {
            json.writeValue(run.resolve(stem + ".meta.json").toFile(), meta);
        }
        meta.put("status", response.statusCode());
        meta.put("responseHeaders", response.headers().map());
        json.writerWithDefaultPrettyPrinter().writeValue(run.resolve(stem + ".meta.json").toFile(), meta);
        boolean isJson = response.headers().firstValue("content-type").orElse("").contains("application/json");
        String raw = new String(response.body(), UTF_8);
        if (isJson) {
            Files.writeString(run.resolve(stem + ".response.json"),
                raw.replaceAll("(\"deletionToken\"\\s*:\\s*\")[^\"]+\"", "$1REDACTED\""));
        } else {
            Files.write(run.resolve(stem + ".response.bin"), response.body());
        }
        assertEquals(status, response.statusCode(), () -> stem + " " + path + " " + raw);
        return isJson ? json.readTree(raw) : json.getNodeFactory().binaryNode(response.body());
    }

    private String body(String name, String text) {
        return "---\nname: " + name + "\ndescription: 整理测试报告\n---\n" + text;
    }

    private List<Map<String,String>> files(String name, String text) {
        return List.of(Map.of("path", "SKILL.md", "text", body(name, text)),
            Map.of("path","references/format.md","text","ref-marker"),
            Map.of("path","scripts/weekly.py","text","print('done')\nopen('weekly.md','w').write('sample')\n"));
    }

    private String space(String role) {
        return role == null ? PUB : PVT;
    }

    private String preview(String role, Object draft) throws Exception {
        return space(role) + "/previews/" + post(space(role) + "/previews", role, draft).get("previewId").asText();
    }

    private JsonNode apply(String role, Object draft) throws Exception {
        String path = preview(role, draft);
        var confirmed = post(path + "/confirm", role, null);
        assertEquals("APPLIED", confirmed.path("status").asText(), confirmed::toString);
        assertEquals("APPLIED", get(path, role).path("status").asText());
        return confirmed.get("item");
    }

    private JsonNode create(String role, String name, String text) throws Exception {
        return apply(role, Map.of("action","CREATE","enabled",true,"files",files(name, text)));
    }

    private Map<String,Object> edit(JsonNode current, String text) {
        return Map.of("action","EDIT","skillId",current.get("id").asText(),"baseVersion",current.get("version").asInt(),
            "expectedRevision",current.get("revision").asInt(),"files",files(current.get("name").asText(), text));
    }

    private JsonNode toggle(String role, JsonNode current, boolean enabled) throws Exception {
        return apply(role, Map.of("action","SET_ENABLED","skillId",current.get("id").asText(),
            "expectedRevision",current.get("revision").asInt(),"enabled",enabled));
    }

    private String scan(String role, Path root, String mode, int count) throws Exception {
        String scans = space(role) + "/scans";
        var result = post(scans, role, Map.of("rootPath",root.toString(),"mode",mode));
        String path = scans + "/" + result.path("scanId").asText();
        var selected = new ArrayList<>();
        for (var item : get(path, role).get("items")) {
            if (item.path("selectable").asBoolean() && selected.size() < count) {
                selected.add(Map.of("candidateId",item.get("candidateId").asText(),"enabled",true));
            }
        }
        assertEquals(count, selected.size(), result::toString);
        var receipt = post(path + "/confirm",role,Map.of("selections",selected));
        assertEquals(count, receipt.get("items").size());
        for (var item : receipt.get("items")) {
            assertEquals("APPLIED", item.get("status").asText(), receipt::toString);
        }
        get(path, role);
        return receipt.at("/items/0/skillId").asText();
    }

    private Map<String,String> token(String path, String role) throws Exception {
        return Map.of("X-Deletion-Token",post(path + "/deletion-preview",role,null).get("deletionToken").asText(),
            "X-Skill-Review","1");
    }

    @Test
    void catalogAndCleanup() throws Exception {
        start("catalog", false);
        subscribe();
        assertEquals(7, get("/skills/capabilities",null).get("apiVersion").asInt());
        assertEquals(0, get(PUB + "/items",null).get("total").asInt());
        call("GET",PUB + "/items",A,null,400);
        call("GET",PVT + "/items",null,null,400);
        // 公共管理不依赖角色。走完整的关联与解除流程，核实旧版下载与外部原件分离。
        Path shared = Files.createDirectories(run.resolve("public-source"));
        Path entry = Files.writeString(shared.resolve("SKILL.md"),body("shared-link", "original"));
        String sharedId = scan(null,shared,"LINK",1);
        String sharedPath = PUB + "/items/" + sharedId;
        Files.writeString(entry,body("shared-link", "revised"));
        assertEquals("UPDATED",post(PUB + "/refresh",null,Map.of("skillId",sharedId)).at("/items/0/status").asText());
        assertEquals(2,get(sharedPath + "/versions",null).get("total").asInt());
        assertEquals(1,get(sharedPath + "/versions/1",null).get("files").size());
        assertTrue(new String(get(sharedPath + "/versions/1/file?path=SKILL.md",null).binaryValue(), UTF_8).contains("original"));
        assertTrue(get(sharedPath + "/versions/2/export",null).binaryValue().length > 0);
        assertTrue(get(sharedPath + "/diff?from=1&to=2",null).toString().contains("revised"));
        get(PUB + "/history?skillId=" + sharedId,null);
        call("DELETE",sharedPath,null,null,204,token(sharedPath,null));
        assertTrue(Files.readString(entry).contains("revised"));
        call("GET",sharedPath,null,null,404);
        var pub = create(null, "Report", "public-marker");
        String c = post("/agents",null,Map.of("name","测试","prompt","输出摘要","enabled",true)).get("id").asText();
        for (String role : List.of(A,B,c)) {
            assertEquals(pub.get("id"), get(VIEW, role).at("/items/0/id"));
        }
        var a = create(A,"Report","private-marker");
        String path = PVT + "/items/" + a.get("id").asText();
        for (String suffix : List.of("", "/versions", "/versions/1", "/versions/1/file?path=SKILL.md", "/versions/1/export")) {
            assertFalse(call("GET",path + suffix,B,null,404).toString().contains("private-marker"));
        }
        assertEquals(a.get("id"),get(VIEW,A).at("/items/0/id"));
        assertEquals(pub.get("id"),get(VIEW,B).at("/items/0/id"));
        a = toggle(A,a,false);
        assertEquals(pub.get("id"),get(VIEW,A).at("/items/0/id"));
        String pref = PUB + "/" + pub.get("id").asText() + "/preference";
        call("PUT",pref,A,Map.of("preference","DISABLED","expectedPreference","FOLLOW"),200);
        assertTrue(get(VIEW,A).get("items").isEmpty());
        pub = toggle(null,pub,false);
        assertTrue(get(VIEW,B).get("items").isEmpty());
        pub = toggle(null,pub,true);
        assertTrue(get(VIEW,A).get("items").isEmpty());
        assertEquals(pub.get("id"),get(VIEW,B).at("/items/0/id"));
        call("PUT",pref,A,Map.of("preference","FOLLOW","expectedPreference","DISABLED"),200);
        a = toggle(A,a,true);
        call("POST",PVT + "/previews",A,Map.of("action","CREATE","enabled",true,"files",files("REPORT","x")),409);
        call("POST",PVT + "/previews",A,Map.of("action","CREATE","enabled",true,"files",List.of(Map.of(
            "path","references/a.md","text","x"))),400);
        String stale = preview(A,edit(a,"stale"));
        a = apply(A,edit(a,"private-v2"));
        call("POST",stale + "/confirm",A,null,409);
        assertEquals(2,get(path + "/versions?page=1&pageSize=10",A).get("total").asInt());
        assertEquals(3,get(path + "/versions/2",A).get("files").size());
        assertTrue(get(path + "/diff?from=1&to=2",A).toString().contains("private-v2"));
        a = apply(A,Map.of("skillId",a.get("id").asText(),"action","RESTORE","expectedRevision",a.get("revision").asInt(),"fromVersion",1));
        assertEquals(3,a.get("version").asInt());
        assertTrue(new String(get(path + "/versions/3/file?path=SKILL.md",A).binaryValue(), UTF_8).contains("private-marker"));
        assertEquals(0,get(path + "/diff?from=1&to=3",A).get("changes").size());
        var entries = new TreeSet<String>();
        try (var zip = new ZipInputStream(new java.io.ByteArrayInputStream(get(path + "/versions/1/export",A).binaryValue()))) {
            for (var file = zip.getNextEntry(); file != null; file = zip.getNextEntry()) {
                entries.add(file.getName());
            }
        }
        assertEquals(Set.of("SKILL.md","scripts/weekly.py","references/format.md"), entries);
        var copied = apply(null,Map.of("action","COPY","skillId",pub.get("id").asText(),"expectedRevision",pub.get("revision").asInt(),
            "fromVersion",1,"targetScope","PRIVATE","targetAgentId",A,"targetName","Copy","enabled",true));
        var second = apply(A,Map.of("action","COPY","skillId",copied.get("id").asText(),"expectedRevision",1,
            "fromVersion",1,"targetScope","PRIVATE","targetAgentId",B,"targetName","Copy","enabled",true));
        var publish = new LinkedHashMap<String,Object>(Map.of("action","PUBLISH","skillId",second.get("id").asText(),
            "expectedRevision",1,"fromVersion",1,"targetScope","PUBLIC","targetName","Shared","enabled",true));
        publish.put("targetAgentId",null);
        var published = apply(B,publish);
        assertEquals(1,published.path("version").asInt());
        get(PVT + "/history?skillId=" + a.path("id").asText() + "&page=1&pageSize=20",A);
        call("DELETE",path,A,null,204,token(path,A));
        call("GET",path,A,null,404);

        Path source = Files.createDirectories(run.resolve("source"));
        for (String name : List.of("alpha","beta","gamma")) {
            Files.writeString(Files.createDirectories(source.resolve(name)).resolve("SKILL.md"),body(name, "initial"));
        }
        String imported = scan(A,source,"IMPORT",2);
        for (String name : List.of("alpha","beta","gamma")) {
            Files.writeString(source.resolve(name).resolve("SKILL.md"),body(name,"changed"));
        }
        assertEquals(1,get(PVT + "/items/" + imported,A).path("version").asInt());
        Path external = Files.createDirectories(run.resolve("external"));
        Path main = Files.writeString(external.resolve("SKILL.md"),body("Report","first"));
        String id = scan(A,external,"LINK",1);
        String link = PVT + "/items/" + id;
        Files.writeString(main,body("Report","second"));
        var refresh = Map.of("skillId",id);
        assertEquals("UPDATED",post(PVT + "/refresh",A,refresh).at("/items/0/status").asText());
        assertEquals("UNCHANGED",post(PVT + "/refresh",A,refresh).at("/items/0/status").asText());
        var linked = apply(A,edit(get(link,A),"third"));
        assertEquals(3,linked.path("version").asInt());
        assertTrue(Files.readString(main).contains("third"));
        Path moved = run.resolve("moved");
        Files.move(external, moved);
        Files.writeString(Files.createDirectory(external).resolve("SKILL.md"),body("Report","swapped"));
        post(PVT + "/refresh",A,refresh);
        assertEquals("REPLACED",get(link,A).path("health").asText());
        assertFalse(get(VIEW,A).toString().contains(pub.get("id").asText()));
        Files.move(external,run.resolve("replacement"));
        Files.move(moved,external);
        post(PVT + "/refresh",A,refresh);
        assertEquals("READY",get(link,A).get("health").asText());
        call("DELETE",link,A,null,204,token(link,A));
        assertTrue(Files.readString(main).contains("third"));
        scan(A,external,"LINK",1);
        var old = token("/agents/writer",null);
        var extra = create(A,"Another","extra");
        call("DELETE","/agents/writer",null,null,409,old);
        var confirm = token("/agents/writer",null);
        call("DELETE","/agents/writer",null,null,403,Map.of("X-Deletion-Token",confirm.get("X-Deletion-Token")));
        Path owner = run.resolve("platform/skills/private/writer");
        Path extraDir = owner.resolve(extra.get("id").asText());
        Path folder;
        try (var kids = Files.list(extraDir)) {
            folder = kids.findFirst().orElseThrow();
        }
        Path original = run.resolve("held");
        Files.move(folder,original);
        Files.createDirectory(folder);
        Files.writeString(folder.resolve("keep.txt"),"unmanaged");
        var failed = call("DELETE","/agents/writer",null,null,503,confirm);
        assertEquals("SKILL_CLEANUP_PENDING",failed.get("code").asText());
        assertTrue(Files.exists(folder.resolve("keep.txt")));
        call("GET","/agents/writer",null,null,404);
        String job = "/skills/cleanups/" + failed.get("cleanupId").asText();
        call("GET",job,B,null,404);
        assertEquals("PENDING_REVIEW",get(job,A).get("status").asText());
        get("/skills/cleanups?status=PENDING_REVIEW",null);
        Files.move(folder,run.resolve("preserved"));
        Files.move(original,folder);
        assertEquals("COMPLETED",post(job + "/retry",A,null).get("status").asText());
        assertFalse(Files.exists(owner));
        assertTrue(Files.readString(main).contains("third"));
        get(PVT + "/items/" + second.get("id").asText(),B);
        get(PUB + "/items/" + published.get("id").asText(),null);
        disconnect("skill.changed","skill.preference.changed","skill.cleanup.changed");
    }

    /** 用原 P6 脚本创建真实库，保留旧文件审批和暂停队列，两个启动周期均不能补选技能。 */
    @Test
    void migratesPendingApprovalAndQueue() throws Exception {
        String batch = "upgrade";
        Path home = Files.createDirectories(evidence.resolve(batch).resolve("platform/data"));
        Path database = home.resolve("platform.db");
        assertFalse(Files.exists(database));
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:sqlite:" + database);
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
        tx.executeWithoutResult(s -> {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/schema-p6.sql")).execute(source);
            assertEquals(6,jdbc.queryForObject("PRAGMA user_version", Integer.class));
            jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('old','writer','P6',1)");
            jdbc.update("""
                INSERT INTO task(id,agent_id,conversation_id,status,goal,delivery_type,file_name,created_at)
                VALUES ('wait','writer','old','WAITING_APPROVAL','P6','TEXT_FILE','p6.txt',1),
                    ('queue','writer','old','QUEUED','$weekly','TEXT',NULL,2)
                """);
            jdbc.update("""
                INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
                VALUES('before','wait',1,'PENDING','TEXT_FILE','p6.txt','previous',8,?,3)
                """, com.agent.manage.artifact.ArtifactService.digest("previous".getBytes(UTF_8)));
        });
        start(batch, false);
        assertEquals("UNRECORDED",get("/tasks/queue/skills",A).get("state").asText());
        create(A,"weekly","will-not-load");
        app.close();
        start(batch, false);
        assertTrue(get("/tasks/queue",A).get("restartPaused").asBoolean());
        assertEquals("UNRECORDED",get("/tasks/wait/skills",A).get("state").asText());
        assertEquals("previous",get("/approvals/before",A).get("content").asText());
        post("/approvals/before/approve",A,Map.of("version",1));
        assertEquals("COMPLETED",get("/tasks/wait",A).get("status").asText());
        assertTrue(get("/tasks/queue",A).get("restartPaused").asBoolean());
        assertTrue(get("/tasks/queue/skills",A).get("items").isEmpty());
    }

    /** 模型传输替身只发出结构化申请，运行时与 OS 探针均使用正式实现。 */
    @Test
    void exercisesRealRuntimeGate() throws Exception {
        start("runtime-gate", true);
        open();
        var runtimes = get("/skills/capabilities",null).get("runtimes");
        assertEquals(3,runtimes.size());
        var files = List.of(Map.of("path","SKILL.md","text",body("checks","runtime check")),
            Map.of("path","scripts/start.py","text","open('weekly.md','w').write('sample')"),
            Map.of("path","scripts/start.ps1","text","[IO.File]::WriteAllText('weekly.md','sample')"),
            Map.of("path","scripts/start.sh","text","printf sample > weekly.md"));
        String skill = apply(A,Map.of("action","CREATE","enabled",true,"files",files)).path("id").asText();
        for (var runtime : runtimes) {
            String suffix = switch (runtime.get("type").asText()) {
                case "PYTHON" -> "py";
                case "POWERSHELL" -> "ps1";
                case "SHELL" -> "sh";
                default -> throw new AssertionError();
            };
            proposal = Map.of("skillId",skill,"relativePath","scripts/start." + suffix,"args",List.of(),
                "inputs",List.of(),"outputs",List.of("weekly.md"),"timeoutSeconds",20,"reason","合成样例");
            // 这里模拟的上游直接把工具拒绝传回调度器，不模拟真实模型收到拒绝后的自然语言回复。
            if (!runtime.get("available").asBoolean()) {
                var rejected = send("$checks 运行 " + suffix, "FAILED");
                assertTrue(Set.of("SKILL_ISOLATION_UNAVAILABLE","SKILL_RUNTIME_UNAVAILABLE")
                    .contains(rejected.path("errorCode").asText()),rejected::toString);
                assertTrue(rejected.path("approvalId").isNull());
                assertEquals(0,get("/skill-executions?taskId=" + rejected.path("id").asText(),A).path("total").asInt());
            } else {
                var pending = send("$checks 运行 " + suffix, "WAITING_APPROVAL");
                var approval = call("POST","/approvals/" + pending.get("approvalId").asText() + "/approve",A,
                    Map.of("version",1),200,REVIEW);
                await(pending.path("id").asText(),"COMPLETED");
                var execution = get("/skill-executions/" + approval.at("/skillResult/executionId").asText(),A);
                assertEquals("SUCCEEDED",execution.path("status").asText());
                assertTrue(execution.at("/outputs/0/verified").asBoolean());
            }
        }
    }

    private String submit(Map<String,Object> data) throws Exception {
        return post("/conversations/" + conversation + "/tasks", A, data).get("id").asText();
    }

    private JsonNode await(String id, String state) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        do {
            Thread.sleep(150);
            JsonNode task = get("/tasks/" + id, A);
            String status = task.get("status").asText();
            if (!Set.of("QUEUED","RUNNING","SAVING").contains(status) || System.nanoTime() > deadline) {
                assertEquals(state, status, task::toString);
                return task;
            }
        } while (true);
    }

    private JsonNode send(String input, String state) throws Exception {
        String id = submit(Map.of("input", input));
        return await(id, state);
    }

    private JsonNode usage(JsonNode task) throws Exception {
        return get("/tasks/" + task.get("id").asText() + "/skills", A);
    }

    private void open() throws Exception {
        get("/models", null);
        conversation = post("/agents/writer/conversations", null, Map.of("title","P7 无项目")).get("id").asText();
    }

    @Test
    void modelBoundaryAndApprovals() throws Exception {
        start("model-double",true);
        open();
        var a = create(A,"weekly","private-marker");
        String id = a.get("id").asText();
        var other = create(null,"other","another");
        var explicit = Map.of("mode","EXPLICIT","selectedIds",List.of(id),"expected",List.of(
            Map.of("skillId",id,"name","weekly","version",1),Map.of("skillId",other.get("id").asText(),"name","other","version",1)));
        var result = post("/skills/resolve",A,Map.of("input","$weekly $other","mode","EXPLICIT","selectedIds", List.of(id)));
        assertEquals("BOTH",result.at("/resolved/0/trigger").asText());
        var unknown = post("/skills/resolve",A,Map.of("input","$missing $200 `$abc` \\$ignore","mode","AUTO","selectedIds",List.of()));
        assertEquals(1,unknown.get("unresolved").size());
        String taskUrl = "/conversations/" + conversation + "/tasks";
        call("POST",taskUrl,A,Map.of("input","$missing"),400);
        String pair = submit(Map.of("input","$weekly $other","skills",explicit));
        var pairUsage = usage(await(pair,"COMPLETED"));
        assertEquals(2,pairUsage.get("items").size());
        call("GET","/tasks/" + pair + "/skills",B,null,404);
        match = id;
        read = id;
        var loaded = usage(send("写一份周报","COMPLETED"));
        assertEquals("LOADED",loaded.get("state").asText());
        assertEquals("references/format.md",loaded.at("/items/0/references/0").asText());
        assertTrue(prompt.contains("private-marker"));
        assertFalse(prompt.contains("ref-marker") || prompt.contains("print('done')"));
        match = null;
        assertEquals("NO_MATCH",usage(send("普通问候","COMPLETED")).path("state").asText());
        assertFalse(prompt.contains("private-marker"));
        String off = submit(Map.of("input","$missing","skills",Map.of("mode","OFF")));
        assertEquals("OFF",usage(await(off,"COMPLETED")).get("state").asText());
        var suggest = Map.<String,Object>of("action","CREATE","enabled",true,"reason","沉淀周报","impact","新增专属",
            "files",files("suggestion","new"));
        proposal = suggest;
        var waiting = send("$weekly 保存方法","WAITING_APPROVAL");
        String approval = "/approvals/" + waiting.get("approvalId").asText();
        assertEquals("PRIVATE",get(approval,A).at("/skillChange/scope").asText());
        call("GET",approval,B,null,404);
        var version = Map.of("version",1);
        call("POST",approval + "/approve",A,version,403);
        call("POST",approval + "/reject",A,version,403);
        call("POST",approval + "/approve",A,Map.of("version",1,"autoContinue",false),400,REVIEW);
        call("POST",approval + "/approve",A,Map.of("version",1,"scope","PUBLIC"),400,REVIEW);
        call("PUT",approval + "/scope",A,Map.of("version",1,"deliveryType","TEXT_FILE","fileName","test.txt"),409);
        get("/approvals?deliveryType=SKILL_CHANGE&status=PENDING&agentId=writer&page=1&pageSize=20",null);
        get("/approvals/statistics?deliveryType=SKILL_CHANGE&agentId=writer&status=PENDING",null);
        String path = PVT + "/items/" + id;
        call("DELETE",path,A,null,409,token(path,A));
        call("DELETE","/agents/writer",null,null,409,token("/agents/writer",null));
        String queued = submit(Map.of("input","$weekly waiting"));
        a = apply(A,edit(a,"changed-in-queue"));
        call("POST",approval + "/reject",A,version,200,REVIEW);
        var current = usage(await(queued,"COMPLETED")).at("/items/0");
        assertEquals(1,current.get("submittedVersion").asInt());
        assertEquals(2,current.get("version").asInt());
        assertTrue(get(PVT + "/items?q=suggestion",A).get("items").isEmpty());
        proposal = suggest;
        waiting = send("$weekly 保存方法","WAITING_APPROVAL");
        approval = "/approvals/" + waiting.get("approvalId").asText();
        String blocked = submit(Map.of("input","$weekly unavailable"));
        a = toggle(A,a,false);
        app.close();
        start("model-double",true);
        assertEquals("PENDING",get(approval,A).get("status").asText());
        assertTrue(get("/tasks/" + blocked,A).get("restartPaused").asBoolean());
        String approve = approval + "/approve";
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var x = pool.submit(() -> call("POST",approve,A,version,200,REVIEW));
            var y = pool.submit(() -> call("POST",approve,A,version,200,REVIEW));
            assertEquals("COMPLETED",x.get().at("/skillResult/status").asText());
            assertEquals(x.get().at("/skillResult/skillId"),y.get().at("/skillResult/skillId"));
        }
        assertEquals(1,get(PVT + "/items?q=suggestion",A).path("total").asInt());
        call("POST","/tasks/" + waiting.path("id").asText() + "/continue",A,
            Map.of("approvalId",waiting.path("approvalId").asText()),409);
        post("/tasks/" + blocked + "/resume",A,null);
        await(blocked,"FAILED");
        a = toggle(A,a,true);
        proposal = Map.of("action","EDIT","skillId",id,"baseVersion",2,"reason","格式升级","impact","仅更新专属",
            "files",files("weekly","edited"));
        var editSuggestion = proposal;
        waiting = send("$weekly 修改","WAITING_APPROVAL");
        call("POST","/approvals/" + waiting.path("approvalId").asText() + "/reject",A,version,200,REVIEW);
        assertEquals(2,get(path,A).path("version").asInt());
        proposal = editSuggestion;
        waiting = send("$weekly 修改","WAITING_APPROVAL");
        JsonNode saved = call("POST","/approvals/" + waiting.path("approvalId").asText() + "/approve",A,version,200,REVIEW);
        assertEquals(3,saved.at("/skillResult/version").asInt(),saved::toString);
        Path linked = Files.createDirectories(run.resolve("link"));
        Path local = Files.writeString(linked.resolve("SKILL.md"),body("local","before"));
        String target = scan(A,linked,"LINK",1);
        proposal = Map.of("action","EDIT","skillId",target,"baseVersion",1,"reason","格式升级","impact","回写测试样本",
            "files",files("local","edited"));
        waiting = send("$local 修改","WAITING_APPROVAL");
        approval = "/approvals/" + waiting.path("approvalId").asText();
        Files.writeString(local,body("local","outside"));
        assertEquals("SKILL_APPROVAL_STALE",call("POST",approval + "/approve",A,version,409,REVIEW).path("code").asText());
        assertTrue(Files.readString(local).contains("outside"));
        assertEquals("SUPERSEDED",get(approval,A).path("status").asText());
        assertEquals("FAILED",get("/tasks/" + waiting.path("id").asText() + "/operations",A).at("/0/status").asText());
        String file = submit(Map.of("input","$weekly 导出","deliveryType","TEXT_FILE","fileName","report.txt"));
        var delivery = await(file,"WAITING_APPROVAL");
        post("/approvals/" + delivery.get("approvalId").asText() + "/approve",A,version);
        await(file,"COMPLETED");
        assertEquals("LOADED",get("/tasks/" + file + "/skills",A).get("state").asText());
    }

    /** 只替换解释器启动层，单次审批、任务调度、输出核验、日志、手动和自动继续均走后端真实实现。 */
    @Test
    void noProjectScriptsWithRunnerDouble() throws Exception {
        start("runner-double",true);
        open();
        subscribe();
        var skill = create(A,"runner","frozen-marker");
        String skillId = skill.get("id").asText();
        var script = Map.<String,Object>of("skillId",skillId,"relativePath","scripts/weekly.py","args",List.of(),
            "inputs",List.of(),"outputs",List.of("weekly.md"),"timeoutSeconds",10,"reason","输出示例");
        var version = Map.of("version",1);
        proposal = script;
        var task = send("$runner 申请执行","WAITING_APPROVAL");
        String approval = "/approvals/" + task.path("approvalId").asText();
        call("POST",approval + "/reject",A,version,200,REVIEW);
        assertEquals(0,executions.get());
        proposal = script;
        task = send("$runner 申请执行","WAITING_APPROVAL");
        approval = "/approvals/" + task.path("approvalId").asText();
        String taskPath = "/tasks/" + task.path("id").asText();
        get(approval + "/script-files",A);
        call("GET",approval + "/script-files",B,null,404);
        assertTrue(new String(get(approval + "/script-files?path=scripts/weekly.py",A).binaryValue(),UTF_8).contains("weekly.md"));
        apply(A, edit(skill, "later-marker"));
        call("POST",approval + "/approve",A,version,403);
        call("POST",approval + "/approve",B,version,404,REVIEW);
        var approved = call("POST",approval + "/approve",A,version,200,REVIEW);
        var repeated = call("POST",approval + "/approve",A,version,200,REVIEW);
        assertEquals(approved.at("/skillResult/executionId"),repeated.at("/skillResult/executionId"));
        await(task.path("id").asText(),"COMPLETED");
        String execution = "/skill-executions/" + approved.at("/skillResult/executionId").asText();
        assertEquals(1, executions.get());
        disconnect("task.skills.changed","skill.execution.changed","skill.execution.log");
        assertEquals(1,get("/skill-executions?taskId=" + task.path("id").asText() + "&skillId=" + skillId
            + "&status=SUCCEEDED&page=1&pageSize=20",A).get("total").asInt());
        var result = get(execution,A);
        assertTrue(result.path("projectId").isNull());
        call("GET",execution,B,null,404);
        get(execution + "/logs?cursor=0&limit=16384",A);
        String output = execution + "/outputs/" + result.at("/outputs/0/id").asText();
        assertEquals("test output",new String(get(output,A).binaryValue(),UTF_8));
        call("GET",output,B,null,404);
        assertEquals(result.get("id"),get(taskPath + "/operations",A).at("/0/executionId"));
        var cont = Map.of("approvalId",task.path("approvalId").asText());
        post(taskPath + "/continue",A,cont);
        await(task.path("id").asText(),"COMPLETED");
        assertTrue(prompt.contains("frozen-marker") && !prompt.contains("later-marker"));
        call("POST",taskPath + "/continue",A,cont,409);
        assertEquals(1,executions.get());
        for (String behavior : List.of("failure","timeout","wait","success")) {
            simulated = behavior;
            proposal = script;
            task = send("$runner 再申请","WAITING_APPROVAL");
            approval = "/approvals/" + task.path("approvalId").asText();
            approved = call("POST",approval + "/approve",A,Map.of("version",1,"autoContinue",true),200,REVIEW);
            execution = "/skill-executions/" + approved.at("/skillResult/executionId").asText();
            if (behavior.equals("wait")) {
                Thread.sleep(200);
                post(execution + "/cancel",A,null);
            }
            await(task.path("id").asText(),behavior.equals("wait") ? "CANCELLED" : behavior.equals("success") ? "COMPLETED" : "FAILED");
            assertEquals(switch (behavior) {
                case "wait" -> "CANCELLED";
                case "timeout" -> "TIMED_OUT";
                case "success" -> "SUCCEEDED";
                default -> "FAILED";
            },get(execution,A).path("status").asText());
            assertEquals(behavior.equals("success"),get("/tasks/" + task.path("id").asText() + "/operations",A)
                .at("/0/continued").asBoolean());
        }
        // 独立库恢复夹具模拟已领取后丢失结算的持久状态，绝不重新派发已批准的脚本。
        String taskId = task.get("id").asText();
        String requestId = task.get("approvalId").asText();
        var db = app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        assertEquals(7,db.queryForObject("PRAGMA user_version",Integer.class));
        assertEquals(1,db.update("UPDATE task SET status='SAVING',finished_at=NULL WHERE id=?",taskId));
        assertEquals(1,db.update("UPDATE task_step SET status='RUNNING',continued=0,finished_at=NULL WHERE approval_id=?",requestId));
        assertEquals(1,db.update("UPDATE skill_execution SET status='RUNNING',finished_at=NULL WHERE approval_id=?",requestId));
        app.close();
        start("runner-double",true);
        assertEquals("PENDING_REVIEW",get(execution,A).get("status").asText());
        assertEquals("PENDING_REVIEW",get(approval,A).at("/skillResult/status").asText());
        assertEquals("PENDING_REVIEW",get("/tasks/" + taskId,A).path("status").asText());
        call("POST",approval + "/approve",A,version,200,REVIEW);
        assertEquals(5,executions.get());
        call("POST","/tasks/" + taskId + "/review",A,Map.of("result","COMPLETED"),409);
        post("/tasks/" + taskId + "/review",A,Map.of("result","INTERRUPTED"));
        call("POST","/tasks/" + taskId + "/continue",A,Map.of("approvalId",requestId),409);
        call("DELETE","/agents/writer",null,null,204,token("/agents/writer",null));
        assertFalse(Files.exists(run.resolve("platform/skills/executions/writer")));
    }
}
