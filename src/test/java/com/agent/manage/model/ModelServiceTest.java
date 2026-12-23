package com.agent.manage.model;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.model.ModelService.Input;
import com.agent.manage.model.ModelService.Selection;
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
    void listsOnlyVisibleFieldsAndChecksVerificationWithoutReloadingCatalog() {
        ModelController controller = new ModelController(models);
        JsonNode list = json.valueToTree(controller.list());
        assertEquals(2, list.size());
        assertTrue(list.get(0).path("isDefault").asBoolean());
        assertFalse(list.get(0).has("internal"));
        assertFalse(list.get(0).path("verified").asBoolean(true));
        assertEquals("image", list.get(0).path("inputModalities").get(1).asText());
        when(auth.isVerified("a")).thenReturn(true);
        assertTrue(controller.list().getFirst().verified());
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
            () -> models.resolve(null, null, "hidden", null)).code());
        assertThrows(ApiException.class, () -> models.resolve("writer", "one", "unknown", "high"));
        assertThrows(ApiException.class, () -> models.resolve("writer", "one", null, ""));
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
