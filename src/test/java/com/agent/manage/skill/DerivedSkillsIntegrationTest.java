package com.agent.manage.skill;

import com.agent.manage.AgentManageApplication;
import com.agent.manage.advice.AdviceService;
import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.codex.TurnTools;
import com.agent.manage.common.ApiException;
import com.agent.manage.continuation.ContinuationService;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.handoff.HandoffService;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.monitor.MonitorSampleService;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** AC16/28 使用真实队列、服务、SQLite 与技能目录，不开放 HTTP 端口。仅替换账号及外部模型。 */
class DerivedSkillsIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ANSWER = """
        {"riskLevel":"WARNING","summary":"容量预警","recommendation":"调整","reason":"余量不足","alternative":"等待"}
        """;
    private final LinkedBlockingQueue<String> matcher = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> denied = new LinkedBlockingQueue<>();

    private ConfigurableApplicationContext isolated(Path data) throws Exception {
        var auth = mock(AuthService.class);
        when(auth.status()).thenReturn(Map.of("status", "READY", "loggedIn", true, "modelVerified", true));
        when(auth.lease(anyBoolean())).thenReturn(new AuthService.Lease("isolated", 0));
        when(auth.lease(anyBoolean(), any())).thenReturn(new AuthService.Lease("isolated", 0));
        when(auth.isVerified("alpha")).thenReturn(true);
        when(auth.verifiedModels()).thenReturn(Set.of("alpha"));
        var engine = mock(CodexEngine.class);
        when(engine.models(anyString(), anyLong())).thenReturn(JSON.readTree("""
            [{"model":"alpha","id":"a","isDefault":true,"defaultReasoningEffort":"medium","inputModalities":["text"]}]
            """));
        when(engine.open(anyString(), any(), anyString(), anyLong(), anyString(), anyBoolean()))
            .thenAnswer(call -> call.getArgument(1) == null ? UUID.randomUUID().toString() : call.getArgument(1));
        when(engine.match(anyString(), anyString(), anyLong(), anyString(), any(), anyString())).thenAnswer(call -> {
            String input = call.getArgument(5);
            matcher.add(input);
            String id = JSON.readTree(input).at("/candidates/0/skillId").asText();
            return JSON.writeValueAsString(Map.of("skillIds", List.of(id)));
        });
        when(engine.start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String input = call.getArgument(2);
            Consumer<String> delta = call.getArgument(3);
            BiConsumer<String, String> finished = call.getArgument(4);
            TurnTools tools = call.getArgument(7);
            tools.started();
            requests.add(input);
            if (input.contains("$来自读数")) {
                for (String name : List.of("propose_change", "propose_script", "propose_command")) {
                    String namespace = name.equals("propose_command") ? "project" : "platform_skills";
                    try {
                        tools.call(JSON.valueToTree(Map.of("namespace", namespace, "tool", name, "arguments", Map.of())));
                    } catch (ApiException forbidden) {
                        denied.add(forbidden.code());
                    }
                }
                delta.accept(ANSWER);
            } else {
                delta.accept("任务资料已整理");
            }
            finished.accept("COMPLETED", null);
            return UUID.randomUUID().toString();
        });
        var runner = new SpringApplication(AgentManageApplication.class);
        runner.setWebApplicationType(WebApplicationType.NONE);
        runner.addInitializers(ctx -> ctx.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("authService", auth);
            factory.registerSingleton("codexEngine", engine);
        }));
        // Logback 的文件句柄跨 Spring 上下文保留，报告日志不能放进 JUnit 清理的临时目录。
        String reports = System.getProperty("test.report.dir");
        Path batch = reports == null ? data.getParent() : Path.of(reports).toAbsolutePath().getParent();
        return runner.run("--platform.data-dir=" + data,
            "--logging.file.name=" + batch.resolve("derived-" + data.getFileName() + ".log"));
    }

    private String create(SkillService catalog, String agent, String body) {
        var request = Map.of("action", "CREATE", "enabled", true, "files", List.of(Map.of(
            "path", "SKILL.md", "text", "---\nname: 规则\ndescription: 预警和排版\n---\n" + body)));
        var draft = catalog.previews.preview(agent, JSON.valueToTree(request));
        return (String) catalog.previews.get(agent, (String) draft.get("previewId"), true).get("skillId");
    }

    private static JsonNode completed(ConfigurableApplicationContext app, String agent, String task) {
        TaskStore store = app.getBean(TaskStore.class);
        await().atMost(Duration.ofSeconds(15)).until(() -> "COMPLETED".equals(store.get(agent, task).status()));
        return JSON.valueToTree(app.getBean(TaskSkills.class).history(store.get(agent, task)));
    }

    @Test
    void derivedTasksResolveOnlyFreshGoalsAndMonitorRemainsReadOnly(@TempDir Path data) throws Exception {
        try (var app = isolated(data)) {
            var catalog = app.getBean(SkillService.class);
            String writer = create(catalog, "writer", "WRITER-ONLY");
            String designer = create(catalog, "designer", "DESIGNER-ONLY");
            var conversation = app.getBean(ConversationService.class).create("writer", "交接测试");
            var source = app.getBean(TaskService.class).submit("writer", conversation.id(), "$规则 初稿", "TEXT", null);
            assertEquals(writer, completed(app, "writer", source.id()).at("/items/0/skillId").asText());
            assertTrue(requests.remove().contains("WRITER-ONLY"));

            var handoffs = app.getBean(HandoffService.class);
            var preview = handoffs.preview("writer", source.id(), new HandoffService.Request(
                "designer", "$规则 设计封面", "SUMMARY", "用户确认的材料 $材料中的标记", null, null, null));
            var handoff = handoffs.confirm("writer", source.id(), preview.handoffId());
            var target = completed(app, "designer", handoff.item().targetTaskId());
            assertEquals(designer, target.at("/items/0/skillId").asText());
            assertEquals("MENTION", target.at("/items/0/trigger").asText());
            String handoffRequest = requests.remove();
            assertTrue(handoffRequest.contains("$材料中的标记"));
            assertTrue(handoffRequest.contains("DESIGNER-ONLY"));
            assertFalse(handoffRequest.contains("WRITER-ONLY"));
            assertTrue(matcher.isEmpty());

            app.getBean(TaskStore.class).saveProgress("writer", source.id(), "已完成 $进度中的标记");
            var continuations = app.getBean(ContinuationService.class);
            var next = continuations.preview("writer", source.id(), new ContinuationService.Request(
                "继续润色", List.of("PROGRESS"), null, null, null));
            var continued = continuations.confirm("writer", source.id(), next.continuationId());
            var resumed = completed(app, "writer", continued.targetTaskId());
            assertEquals(writer, resumed.at("/items/0/skillId").asText());
            assertEquals("AUTO", resumed.at("/items/0/trigger").asText());
            assertEquals("继续润色", JSON.readTree(matcher.remove()).path("goal").asText());
            assertTrue(requests.remove().contains("$进度中的标记"));

            var rule = app.getBean(MonitorRuleService.class).create("writer", new MonitorRuleService.Definition(
                "容量", "HTTP", "磁盘", "余量", "%", "BELOW", 30d, 15d, 40d, 600, true,
                "监控预警", false, null, true));
            var receipt = app.getBean(MonitorSampleService.class).accept("writer", rule.rule().id(),
                new MonitorSampleService.Sample("sample", 25, System.currentTimeMillis(), Map.of("text", "$来自读数")));
            var advice = app.getBean(AdviceService.class);
            var filter = new AdviceService.Filter("writer", rule.rule().id(), receipt.eventId(), null);
            await().atMost(Duration.ofSeconds(15)).until(() -> advice.list(filter, 1, 10).items()
                .stream().anyMatch(a -> "VALID".equals(a.status())));
            var monitored = completed(app, "writer", advice.list(filter, 1, 10).items().getFirst().taskId());
            assertEquals("AUTO", monitored.at("/items/0/trigger").asText());
            String match = matcher.remove();
            assertTrue(match.contains("监控预警"));
            assertFalse(match.contains("$来自读数"));
            assertFalse(match.contains("WRITER-ONLY"));
            assertTrue(requests.remove().contains("$来自读数"));
            assertEquals(List.of("SKILL_ACTION_DENIED", "SKILL_ACTION_DENIED", "SKILL_ACTION_DENIED"), List.copyOf(denied));
        }
    }
}
