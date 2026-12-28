package com.agent.manage.model;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.model.ModelService.Input;
import com.agent.manage.model.ModelService.Selection;
import com.agent.manage.task.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 模拟两种能力不同的模型，目录、设置和授权相互独立。全程仅使用内存数据库。 */
class ModelServiceTest {
    private final AuthService auth = mock(AuthService.class);
    private final CodexEngine engine = mock(CodexEngine.class);
    private final ObjectMapper json = new ObjectMapper();
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ModelService models;
    private JsonNode catalog;

    @BeforeEach
    void setup() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('one','writer','示例',1)");
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        catalog = json.readTree("""
            [
              {"id":"a-display-id","model":"a","isDefault":true,"defaultReasoningEffort":"medium",
               "supportedReasoningEfforts":[{"reasoningEffort":"medium"},{"reasoningEffort":"high"}],
               "inputModalities":["text","image"],"internal":"hidden-field"},
              {"id":"b","model":"b","defaultReasoningEffort":"low",
               "supportedReasoningEfforts":[{"reasoningEffort":"low"},{"reasoningEffort":"medium"}]},
              {"id":"hidden","model":"hidden","hidden":true,"defaultReasoningEffort":"high"}
            ]
            """);
        when(auth.generation()).thenReturn(1L);
        when(auth.lease(true)).thenReturn(new AuthService.Lease("first", 1));
        when(engine.models("first", 1)).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return catalog;
        });
        models = service("");
    }

    private ModelService service(String configuredModel) {
        return new ModelService(jdbc, auth, engine, new PlatformProperties(null, null, configuredModel), tx);
    }

    @AfterEach
    void close() {
        source.close();
    }

    @Test
    void listsHiddenModelsAndChecksVerificationWithoutReloadingCatalog() {
        ModelController controller = new ModelController(models);
        JsonNode list = json.valueToTree(controller.list());
        assertEquals(3, list.size());
        assertTrue(list.get(2).path("hidden").asBoolean());
        assertEquals("UNVERIFIED", list.get(2).path("availability").asText());
        assertTrue(list.get(0).path("supportsReasoningEffort").asBoolean());
        assertTrue(list.get(0).path("isDefault").asBoolean());
        assertFalse(list.get(0).has("internal"));
        assertFalse(list.get(0).path("verified").asBoolean(true));
        assertEquals("image", list.get(0).path("inputModalities").get(1).asText());
        when(auth.isVerified("a")).thenReturn(true);
        when(auth.modelFailure("b")).thenReturn("UNAVAILABLE");
        assertTrue(controller.list().getFirst().verified());
        assertEquals("AVAILABLE", controller.list().getFirst().availability());
        assertEquals("UNAVAILABLE", controller.list().get(1).availability());
        assertFalse(controller.list().getLast().verified());
        verify(engine).models("first", 1);
        controller.refresh();
        verify(engine, times(2)).models("first", 1);
    }

    @Test
    void resolvesOverridesWithoutMutatingPreviousTaskOrAnotherRole() {
        assertEquals(new Selection("a", "medium", "PLATFORM", "MODEL_DEFAULT"),
            models.resolve("writer", "one", null, null));
        models.update(null, null, new Input("a", "high"));
        models.update("writer", null, new Input("b", null));
        assertEquals(new Selection("b", "low", "AGENT", "MODEL_DEFAULT"),
            models.resolve("writer", "one", null, null));
        assertEquals(new Selection("a", "high", "PLATFORM", "PLATFORM"),
            models.resolve("designer", null, null, null));
        models.setConversation("writer", "one", null, "medium");
        var previous = models.resolve("writer", "one", null, "low");
        assertEquals(new Selection("b", "low", "AGENT", "TASK"), previous);
        assertEquals(new Selection("b", "medium", "AGENT", "CONVERSATION"),
            models.resolve("writer", "one", null, null));
        models.update("writer", "one", new Input("a", "high"));
        assertEquals(new Selection("b", "low", "TASK", "MODEL_DEFAULT"),
            models.resolve("writer", "one", "b", null));
        assertEquals(new Selection("a", "high", "CONVERSATION", "CONVERSATION"),
            service("").get("writer", "one").effective());
        assertEquals("b", previous.model());
        assertEquals("low", models.update("writer", "one", new Input(null, null)).effective().reasoningEffort());
        assertNull(models.get("writer", "one").model());
    }

    @Test
    void rejectsUnknownModelsAndRestoresPriorSettingsAfterRejectedUpdate() {
        var before = models.update("writer", null, new Input("b", "low"));
        assertEquals("UNSUPPORTED_REASONING_EFFORT", assertThrows(ApiException.class,
            () -> models.update("writer", null, new Input("b", "high"))).code());
        assertEquals(before, models.get("writer", null));
        assertEquals("MODEL_NOT_FOUND", assertThrows(ApiException.class,
            () -> models.resolve(null, null, "unknown", null)).code());
        assertEquals("hidden", models.resolve(null, null, "hidden", null).model());
        assertThrows(ApiException.class, () -> models.resolve("writer", "one", "unknown", "high"));
        assertThrows(ApiException.class, () -> models.resolve("writer", "one", null, ""));
    }

    @Test
    void handlesAbsentDefaultNoEffortAndUnsupportedTextIndependently() throws Exception {
        catalog = json.readTree("""
            [{"model":"base","isDefault":true,"defaultReasoningEffort":"high"},
             {"model":"no-default","supportedReasoningEfforts":[{"reasoningEffort":"medium"}]},
             {"model":"plain","hidden":true,"supportedReasoningEfforts":[],"inputModalities":["text"]},
             {"model":"audio","inputModalities":["audio"]}]
            """);
        List<ModelService.Entry> entries = models.models(false);
        assertEquals(4, entries.size());
        assertTrue(entries.get(1).details().supportsReasoningEffort());
        assertFalse(entries.get(2).details().supportsReasoningEffort());
        assertEquals("UNSUPPORTED_INPUT", entries.get(3).availability());
        assertEquals("UNSUPPORTED_INPUT", assertThrows(ApiException.class,
            () -> models.update(null, null, new Input("audio", null))).code());
        assertEquals("high", models.resolve(null, null, null, null).reasoningEffort());
        assertNull(models.resolve(null, null, "no-default", null).reasoningEffort());
        assertEquals("medium", models.resolve(null, null, "no-default", "medium").reasoningEffort());
        models.update("writer", "one", new Input("base", "high"));
        Selection plain = models.resolve("writer", "one", "plain", null);
        assertNull(plain.reasoningEffort());
        assertNull(plain.reasoningEffortSource());
        assertEquals("UNSUPPORTED_REASONING_EFFORT", assertThrows(ApiException.class,
            () -> models.resolve("writer", "one", "plain", "high")).code());
    }

    /** 只使用模拟推理服务。重复提交、失败后的后续项和事件轮询都不会隐式重复推理。 */
    @Test
    void verifiesExactlyTheSelectedModelsAndKeepsGoingAfterASingleRejection() throws Exception {
        TaskService tasks = mock(TaskService.class);
        var batch = new ModelVerificationService(jdbc, tx, models, auth, tasks);
        CountDownLatch release = new CountDownLatch(1);
        when(tasks.verify("a", null)).thenAnswer(call -> {
            release.await(5, TimeUnit.SECONDS);
            throw new ApiException(502, "MODEL_UNAVAILABLE", "模型不可用");
        });
        var job = batch.submit(List.of("a", "hidden"));
        try {
            assertEquals("QUEUED", job.status());
            assertEquals(2, job.total());
            assertEquals("VERIFICATION_BUSY", assertThrows(ApiException.class,
                () -> batch.submit(List.of("b"))).code());
        } finally {
            release.countDown();
        }
        var result = await(batch, job.id());
        assertEquals("COMPLETED", result.status());
        assertEquals(2, result.completed());
        assertEquals("UNAVAILABLE", result.items().getFirst().status());
        assertEquals("AVAILABLE", result.items().getLast().status());
        assertEquals(result, batch.detail(job.id()));
        verify(tasks).verify("a", null);
        verify(tasks).verify("hidden", null);
        verifyNoMoreInteractions(tasks);
    }

    @Test
    void rejectsInvalidBatchesBeforeInferenceAndStopsOnQuota() throws Exception {
        TaskService tasks = mock(TaskService.class);
        var batch = new ModelVerificationService(jdbc, tx, models, auth, tasks);
        assertThrows(ApiException.class, () -> batch.submit(List.of("a", "a")));
        assertThrows(ApiException.class, () -> batch.submit(List.of("a", "unknown")));
        assertThrows(ApiException.class, () -> batch.detail("missing"));
        when(auth.status()).thenReturn(Map.of("status", "USAGE_LIMIT"));
        assertEquals("USAGE_LIMIT", assertThrows(ApiException.class, () -> batch.submit(List.of("a"))).code());
        verifyNoInteractions(tasks);
        when(auth.status()).thenReturn(Map.of("status", "UNVERIFIED"));
        when(tasks.verify("b", null)).thenThrow(new ApiException(429, "USAGE_LIMIT", "额度不足"));
        var stopped = await(batch, batch.submit(List.of("a", "b", "hidden")).id());
        assertEquals("STOPPED", stopped.status());
        assertEquals("USAGE_LIMIT", stopped.errorCode());
        assertEquals("AVAILABLE", stopped.items().getFirst().status());
        assertEquals("SKIPPED", stopped.items().getLast().status());
        verify(tasks, never()).verify("hidden", null);
    }

    @Test
    void recordsAnInterruptedJobOnRestartWithoutCallingAnyModel() {
        TaskService tasks = mock(TaskService.class);
        var batch = new ModelVerificationService(jdbc, tx, models, auth, tasks);
        jdbc.update("INSERT INTO model_verification_job(id,status,created_at) VALUES ('old','RUNNING',1)");
        jdbc.update("""
            INSERT INTO model_verification_item(job_id,position,model,status,finished_at)
            VALUES ('old',1,'a','AVAILABLE',2),('old',2,'b','RUNNING',NULL),('old',3,'hidden','PENDING',NULL)
            """);
        batch.recover();
        batch.recover();
        var job = batch.detail("old");
        assertEquals("INTERRUPTED", job.status());
        assertEquals("AVAILABLE", job.items().getFirst().status());
        assertEquals("INTERRUPTED", job.items().get(1).status());
        assertEquals("SKIPPED", job.items().getLast().status());
        verifyNoInteractions(tasks, engine);
    }

    private ModelVerificationService.Job await(ModelVerificationService batch, String id) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            var job = batch.detail(id);
            if (job.finishedAt() != null) {
                return job;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("模拟验证作业未结束");
    }

    @Test
    void respectsConfiguredDefaultAndDoesNotSubstituteAnotherModel() {
        assertEquals("b", service("b").resolve(null, null, null, null).model());
        ModelService unavailable = service("missing");
        assertThrows(ApiException.class, () -> unavailable.resolve(null, null, null, null));
        assertEquals("a", unavailable.resolve(null, null, "a", null).model());
        assertEquals("b", unavailable.update(null, null, new Input("b", null)).effective().model());
    }

    @Test
    void protectsConversationOwnershipAndArchivedSettings() {
        models.setConversation("writer", "one", null, null);
        verifyNoInteractions(engine);
        assertEquals("CONVERSATION_NOT_FOUND", assertThrows(ApiException.class,
            () -> models.get("designer", "one")).code());
        assertEquals("AGENT_NOT_FOUND", assertThrows(ApiException.class,
            () -> models.get("unknown", null)).code());
        assertThrows(ApiException.class, () -> models.setConversation("designer", "one", "b", null));
        jdbc.update("UPDATE conversation SET archived_at=2 WHERE id='one'");
        assertEquals("CONVERSATION_ARCHIVED", assertThrows(ApiException.class,
            () -> models.update("writer", "one", new Input("b", null))).code());
        assertEquals("a", models.get("writer", "one").effective().model());
        jdbc.update("UPDATE agent SET deleted_at=2 WHERE id='writer'");
        assertThrows(ApiException.class, () -> models.get("writer", "one"));
    }

    @Test
    void preloadsBeforeTransactionAndInvalidatesOnCredentialChange() {
        assertThrows(ApiException.class, () -> tx.executeWithoutResult(status -> models.preload()));
        verifyNoInteractions(engine);
        models.preload();
        tx.executeWithoutResult(status -> models.setConversation("writer", "one", "b", "low"));
        when(auth.generation()).thenReturn(2L);
        when(auth.lease(true)).thenReturn(new AuthService.Lease("second", 2));
        when(engine.models("second", 2)).thenReturn(catalog);
        assertEquals("b", models.resolve("writer", "one", null, null).model());
        verify(engine).models("second", 2);
        when(auth.generation()).thenReturn(3L);
        assertEquals("AUTH_CHANGED", assertThrows(ApiException.class, () -> models.models(true)).code());
    }

    @Test
    void refusesEmptyCatalogAndNewlyRemovedDefaults() throws Exception {
        models.update("writer", null, new Input("b", "medium"));
        when(engine.models("first", 1)).thenReturn(json.readTree("[]"));
        assertEquals("MODEL_CATALOG_EMPTY", assertThrows(ApiException.class, () -> models.models(true)).code());
        when(engine.models("first", 1)).thenReturn(json.createArrayNode().add(catalog.get(0)));
        models.models(true);
        assertEquals("MODEL_NOT_FOUND", assertThrows(ApiException.class,
            () -> models.resolve("writer", null, null, null)).code());
        assertEquals("a", models.update("writer", null, new Input(null, null)).effective().model());
    }
}
