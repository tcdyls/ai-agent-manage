package com.agent.manage.model;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 目录描述客户端支持的组合，账号实际通过推理验证的模型由授权服务单独维护。 */
@Service
public class ModelService {
    private static final Logger LOG = LoggerFactory.getLogger(ModelService.class);
    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final CodexEngine engine;
    private final String configuredModel;
    private final TransactionTemplate transactions;
    private volatile Catalog cached;

    public ModelService(JdbcTemplate jdbc, AuthService auth, CodexEngine engine,
                        PlatformProperties properties, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.engine = engine;
        this.configuredModel = properties.model();
        this.transactions = transactions;
    }

    public record Effort(String reasoningEffort, String description) {
    }

    public record Model(String id, String model, String displayName, String description,
                        @JsonProperty("isDefault") boolean isDefault, List<Effort> supportedReasoningEfforts,
                        String defaultReasoningEffort, List<String> inputModalities,
                        boolean hidden, boolean supportsReasoningEffort) {
        /** 旧版目录可能省略输入类型，仅在明确排除文本时阻止平台的纯文本请求。 */
        boolean acceptsText() {
            return inputModalities.isEmpty() || inputModalities.contains("text");
        }
    }

    public record Entry(@JsonUnwrapped Model details, boolean verified, String availability) {
    }

    private record Catalog(long generation, List<Model> models) {
    }

    /** PUT 为全量替换，空值表示该字段由上层提供。 */
    public record Input(@Size(max = 128) String model, @Size(max = 32) String reasoningEffort) {
    }

    /** 入队后使用该次解析的值和来源，后续调整默认设置不改变已提交的任务。 */
    public record Selection(String model, String reasoningEffort, String modelSource, String reasoningEffortSource) {
        /** 同一模型可以只改强度。切换模型时清除上一模型的强度，防止跨模型套用。 */
        private Selection override(String scope, Input input) {
            if (input == null) {
                return this;
            }
            String nextModel = input.model() == null ? model : input.model();
            boolean changed = nextModel != null && !nextModel.equals(model);
            String effort = changed ? null : reasoningEffort;
            String source = changed ? null : reasoningEffortSource;
            return new Selection(nextModel, input.reasoningEffort() == null ? effort : input.reasoningEffort(),
                input.model() == null ? modelSource : scope, input.reasoningEffort() == null ? source : scope);
        }
    }

    public record Settings(String model, String reasoningEffort, Selection effective) {
    }

    /** 目录刷新不发起验证请求。验证状态随账号变化即时更新，不跟随目录缓存。 */
    public List<Entry> models(boolean refresh) {
        Catalog catalog = catalog(refresh);
        List<Entry> entries = catalog.models().stream()
            .map(model -> {
                boolean verified = auth.isVerified(model.model());
                String availability = model.acceptsText() ? (verified ? "AVAILABLE" : auth.modelFailure(model.model()))
                    : "UNSUPPORTED_INPUT";
                return new Entry(model, verified, availability == null ? "UNVERIFIED" : availability);
            }).toList();
        checkGeneration(catalog);
        return entries;
    }

    /** 创建会话或派生任务时先在写事务外获取目录。 */
    public void preload() {
        catalog(false);
    }

    /** 授权更换后不复用旧进程的目录。持有 SQLite 连接时禁止等待授权续期或 Codex RPC。 */
    private Catalog catalog(boolean refresh) {
        Catalog value = cached;
        if (!refresh && value != null && value.generation() == auth.generation()) {
            return value;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new ApiException(409, "AUTH_CHANGED", "请在当前授权下重新加载模型目录");
        }
        synchronized (this) {
            if (!refresh && cached != null && cached.generation() == auth.generation()) {
                return cached;
            }
            AuthService.Lease lease = auth.lease(true);
            JsonNode data = engine.models(lease.token(), lease.generation());
            Catalog loaded = new Catalog(lease.generation(), parse(data));
            checkGeneration(loaded);
            cached = loaded;
            LOG.info("已加载模型目录 数量={}", loaded.models().size());
            return loaded;
        }
    }

    private void checkGeneration(Catalog catalog) {
        if (catalog.generation() != auth.generation()) {
            throw new ApiException(409, "AUTH_CHANGED", "授权已更新，请刷新模型目录");
        }
    }

    /** hidden 只影响原生选择器的展示。模型标识、文本能力、强度和本账号验证结果分别处理。 */
    private static List<Model> parse(JsonNode data) {
        List<Model> models = new ArrayList<>();
        for (JsonNode item : data) {
            String model = item.path("model").asText("");
            String defaultEffort = item.path("defaultReasoningEffort").asText("");
            if (model.isBlank()) {
                continue;
            }
            List<Effort> efforts = new ArrayList<>();
            for (JsonNode option : item.path("supportedReasoningEfforts")) {
                String effort = option.path("reasoningEffort").asText("");
                if (!effort.isBlank()) {
                    efforts.add(new Effort(effort, option.path("description").asText("")));
                }
            }
            List<String> modalities = new ArrayList<>();
            for (JsonNode modality : item.path("inputModalities")) {
                modalities.add(modality.asText());
            }
            // 部分客户端只声明默认值，显式空的选项数组则表示不开放强度控制。
            boolean supportsEffort = !efforts.isEmpty() || (!item.has("supportedReasoningEfforts") && !defaultEffort.isBlank());
            models.add(new Model(item.path("id").asText(model), model, item.path("displayName").asText(model),
                item.path("description").asText(""), item.path("isDefault").asBoolean(), List.copyOf(efforts),
                supportsEffort && !defaultEffort.isBlank() ? defaultEffort : null, List.copyOf(modalities),
                item.path("hidden").asBoolean(), supportsEffort));
        }
        if (models.isEmpty()) {
            throw new ApiException(502, "MODEL_CATALOG_EMPTY", "未获取到可选择的模型，请刷新目录");
        }
        return List.copyOf(models);
    }

    /** 提交任务和验证指定模型共用解析规则，目标模型未验证时仍可解析其合法参数。 */
    public Selection resolve(String agentId, String conversationId, String model, String reasoningEffort) {
        Catalog catalog = catalog(false);
        return transactions.execute(tx -> {
            requireOwner(agentId, conversationId, false);
            return select(catalog, layers(agentId, conversationId), new Input(model, reasoningEffort));
        });
    }

    /** 新建会话且没有覆盖项时无需登录或启动模型进程。 */
    public void setConversation(String agentId, String conversationId, String model, String reasoningEffort) {
        if (model != null || reasoningEffort != null) {
            update(agentId, conversationId, new Input(model, reasoningEffort));
        }
    }

    /** 读取本层的原始设置及继承后的最终值。 */
    public Settings get(String agentId, String conversationId) {
        return settings(agentId, conversationId, null);
    }

    /** 配置不符合目录约束时回滚，保留原有设置供下一次任务使用。 */
    public Settings update(String agentId, String conversationId, Input input) {
        Settings saved = settings(agentId, conversationId, input);
        LOG.info("已更新模型设置 agentId={} conversationId={}", agentId, conversationId);
        return saved;
    }

    private Settings settings(String agentId, String conversationId, Input input) {
        Catalog catalog = catalog(false);
        String scope = conversationId != null ? "CONVERSATION" : agentId != null ? "AGENT" : "PLATFORM";
        String owner = conversationId != null ? conversationId : agentId != null ? agentId : "default";
        return transactions.execute(tx -> {
            requireOwner(agentId, conversationId, input != null);
            if (input != null) {
                if (input.model() == null && input.reasoningEffort() == null) {
                    jdbc.update("DELETE FROM model_setting WHERE scope=? AND owner_id=?", scope, owner);
                } else {
                    jdbc.update("""
                        INSERT INTO model_setting(scope,owner_id,model,reasoning_effort) VALUES (?,?,?,?)
                        ON CONFLICT(scope,owner_id) DO UPDATE SET model=excluded.model,
                            reasoning_effort=excluded.reasoning_effort
                        """, scope, owner, input.model(), input.reasoningEffort());
                }
            }
            Map<String, Input> layers = layers(agentId, conversationId);
            Input current = layers.getOrDefault(scope, new Input(null, null));
            return new Settings(current.model(), current.reasoningEffort(), select(catalog, layers, null));
        });
    }

    /** 会话设置必须同时匹配角色和会话，已归档仅允许查询。 */
    private void requireOwner(String agentId, String conversationId, boolean write) {
        if (conversationId != null) {
            boolean archived = jdbc.query("""
                SELECT c.archived_at IS NOT NULL FROM conversation c
                JOIN agent a ON a.id=c.agent_id AND a.deleted_at IS NULL WHERE c.id=? AND c.agent_id=?
                """, (row, index) -> row.getBoolean(1), conversationId, agentId)
                .stream().findFirst().orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "会话不存在"));
            if (write && archived) {
                throw new ApiException(409, "CONVERSATION_ARCHIVED", "会话已归档，请先取消归档");
            }
        } else if (agentId != null && jdbc.queryForObject(
            "SELECT count(*) FROM agent WHERE id=? AND deleted_at IS NULL", Integer.class, agentId) == 0) {
            throw new ApiException(404, "AGENT_NOT_FOUND", "角色不存在");
        }
    }

    private Map<String, Input> layers(String agentId, String conversationId) {
        Map<String, Input> layers = new HashMap<>();
        jdbc.query("""
            SELECT scope,model,reasoning_effort FROM model_setting
            WHERE (scope='PLATFORM' AND owner_id='default') OR (scope='AGENT' AND owner_id=?)
               OR (scope='CONVERSATION' AND owner_id=?)
            """, row -> {
            layers.put(row.getString("scope"), new Input(row.getString("model"), row.getString("reasoning_effort")));
        }, agentId, conversationId);
        return layers;
    }

    /** 从低到高应用覆盖项，只验证最终组合。失效的上层默认值不妨碍用户改选有效模型。 */
    private Selection select(Catalog catalog, Map<String, Input> layers, Input task) {
        checkGeneration(catalog);
        String fallback = StringUtils.hasText(configuredModel) ? configuredModel
            : catalog.models().stream().filter(Model::isDefault).map(Model::model).findFirst().orElse(null);
        Selection selected = new Selection(fallback, null, "PLATFORM", null)
            .override("PLATFORM", layers.get("PLATFORM"))
            .override("AGENT", layers.get("AGENT"))
            .override("CONVERSATION", layers.get("CONVERSATION"))
            .override("TASK", task);
        Model model = catalog.models().stream().filter(item -> item.model().equals(selected.model()))
            .findFirst().orElseThrow(() -> new ApiException(400, "MODEL_NOT_FOUND", "请从当前模型目录选择模型"));
        if (!model.acceptsText()) {
            throw new ApiException(400, "UNSUPPORTED_INPUT", "该模型未声明文本输入能力，不能用于当前任务");
        }
        if (selected.reasoningEffort() == null) {
            return new Selection(model.model(), model.defaultReasoningEffort(), selected.modelSource(),
                model.defaultReasoningEffort() == null ? null : "MODEL_DEFAULT");
        }
        if (!selected.reasoningEffort().equals(model.defaultReasoningEffort())
            && model.supportedReasoningEfforts().stream()
                .noneMatch(option -> option.reasoningEffort().equals(selected.reasoningEffort()))) {
            throw new ApiException(400, "UNSUPPORTED_REASONING_EFFORT", "该模型不支持所选推理强度，请重新选择");
        }
        return selected;
    }
}
