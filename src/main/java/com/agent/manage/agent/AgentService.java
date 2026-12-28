package com.agent.manage.agent;

import com.agent.manage.common.ApiException;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.skill.SkillCleanup;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 角色资料与实际任务状态。改名只更新资料，不能更改所属会话和运行目录。 */
@Service
public class AgentService {
    private static final Logger LOG = LoggerFactory.getLogger(AgentService.class);
    private static final long PREVIEW_TTL = Duration.ofMinutes(5).toMillis();
    private static final String DELETION_IMPACT = "隐藏角色及其会话、消息、记忆、任务、监控规则、经验、结构化进度和续接记录，保留本地记录、文件及对方已接收的交接材料。";

    /** 有后续任务排队时，优先展示当前任务的状态。 */
    private static final String SELECT_AGENT = """
        SELECT a.id, a.name, a.description, a.prompt, a.enabled, a.created_at, a.updated_at,
               CASE WHEN a.enabled = 0 THEN 'DISABLED' ELSE
                 COALESCE((SELECT t.status FROM task t WHERE t.agent_id = a.id
                           AND t.status IN ('RUNNING', 'INTERRUPTING', 'QUEUED', 'WAITING_APPROVAL', 'SAVING')
                           ORDER BY CASE WHEN t.status = 'QUEUED' THEN 1 ELSE 0 END LIMIT 1), 'IDLE')
               END AS status
        FROM agent a WHERE a.deleted_at IS NULL
        """;
    private static final RowMapper<Agent> AGENT_MAPPER = (row, index) -> new Agent(
        row.getString("id"), row.getString("name"), row.getString("description"), row.getString("prompt"),
        row.getString("status"), row.getBoolean("enabled"), row.getLong("created_at"), row.getLong("updated_at"));

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MonitorRuleService monitors;
    /** 每个角色只保留最近一次预览。重启后用户需重新预览，避免复用旧授权。 */
    private final Map<String, DeletionPreview> previews = new ConcurrentHashMap<>();

    @Autowired
    public AgentService(JdbcTemplate jdbc, MonitorRuleService monitors) {
        this(jdbc, Clock.systemUTC(), monitors);
    }

    AgentService(JdbcTemplate jdbc, Clock clock, MonitorRuleService monitors) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.monitors = monitors;
    }

    /** 标识由服务端生成，名称可以重复。 */
    public record Create(@NotBlank @Size(max = 64) String name, @Size(max = 512) String description,
                         @NotBlank @Size(max = 8000) String prompt, Boolean enabled) {
    }

    /** 提交的完整角色资料不包含标识和运行状态。 */
    public record Profile(@NotBlank @Size(max = 64) String name,
                          @NotNull @Size(max = 512) String description,
                          @NotBlank @Size(max = 8000) String prompt) {
    }

    /** 运行状态来自任务表，页面重新连接后可以直接读取。 */
    public record Agent(String id, String name, String description, String prompt, String status,
                        Boolean enabled, Long createdAt, Long updatedAt) {
    }

    /** 保留无条件列出全部可见角色的调用方式。 */
    public List<Agent> list() {
        return jdbc.query(SELECT_AGENT + " ORDER BY a.rowid", AGENT_MAPPER);
    }

    /** 单机角色列表仍返回数组。关键词按字面匹配，避免将用户的百分号等解释为通配符。 */
    public List<Agent> list(String keyword, String status, Boolean enabled) {
        String needle = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        return list().stream()
            .filter(agent -> enabled == null || enabled.equals(agent.enabled()))
            .filter(agent -> status == null || status.equals(agent.status()))
            .filter(agent -> needle.isEmpty() || agent.name().toLowerCase(Locale.ROOT).contains(needle)
                || agent.description().toLowerCase(Locale.ROOT).contains(needle))
            .toList();
    }

    /** 新角色没有预设记忆和会话，首次执行任务时再创建工作区。 */
    @Transactional
    public Agent create(Create input) {
        String id = UUID.randomUUID().toString();
        long now = clock.millis();
        jdbc.update("""
            INSERT INTO agent (id, name, description, prompt, enabled, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, id, input.name().strip(), input.description() == null ? "" : input.description(),
            input.prompt(), !Boolean.FALSE.equals(input.enabled()), now, now);
        LOG.info("已创建角色 agentId={}", id);
        return get(id);
    }

    /** 读取角色并区分“角色不存在”和“角色当前无数据”。 */
    public Agent get(String agentId) {
        return find(agentId).orElseThrow(() -> new ApiException(404, "AGENT_NOT_FOUND", "角色不存在"));
    }

    /** 任务完成到发送状态通知之间，用户可能已删除角色。 */
    public Optional<Agent> find(String agentId) {
        return jdbc.query(SELECT_AGENT + " AND a.id = ?", AGENT_MAPPER, agentId).stream().findFirst();
    }

    /** 停用的角色可以查阅历史记录，但不能创建新会话或发起推理。 */
    public Agent requireEnabled(String agentId) {
        Agent agent = get(agentId);
        if (!agent.enabled()) {
            throw new ApiException(409, "AGENT_DISABLED", "角色已停用，请先启用");
        }
        return agent;
    }

    /** 用同一事务返回本次编辑的结果，避免返回稍后提交的另一份资料。 */
    @Transactional
    public Agent update(String agentId, Profile profile) {
        jdbc.update("""
            UPDATE agent SET name = ?, description = ?, prompt = ?, updated_at = ?
            WHERE id = ? AND deleted_at IS NULL
            """, profile.name().strip(), profile.description(), profile.prompt(), clock.millis(), agentId);
        Agent result = get(agentId);
        invalidatePreview(agentId);
        LOG.info("角色资料已更新 agentId={}", result.id());
        return result;
    }

    /** 停用和提交任务使用同一个短事务边界。进程回收在方法提交后执行。 */
    @Transactional
    public Agent setEnabled(String agentId, boolean enabled) {
        Agent agent = get(agentId);
        if (enabled == agent.enabled()) {
            return agent;
        }
        if (!enabled) {
            requireIdle(agentId, null);
            monitors.pauseAgent(agentId);
        }
        jdbc.update("UPDATE agent SET enabled = ?, updated_at = ? WHERE id = ? AND deleted_at IS NULL",
            enabled, clock.millis(), agentId);
        invalidatePreview(agentId);
        LOG.info("已更新角色启用状态 agentId={} enabled={}", agentId, enabled);
        return get(agentId);
    }

    /** 会话归档只检查该会话，停用和删除角色则检查角色下的所有任务。 */
    public void requireIdle(String agentId, String conversationId) {
        List<String> ids = activeTaskIds(agentId, conversationId);
        if (!ids.isEmpty()) {
            throw new ApiException(409, "ACTIVE_TASKS", "请先处理以下活动任务：" + String.join("、", ids));
        }
    }

    /** 项目解绑前必须保留人工核对入口，防止删除角色后项目被待核对任务永久占用。 */
    private List<String> activeTaskIds(String agentId, String conversationId) {
        return jdbc.queryForList("""
            SELECT id FROM task WHERE agent_id = ? AND (? IS NULL OR conversation_id = ?)
            AND (status IN ('QUEUED', 'RUNNING', 'INTERRUPTING', 'WAITING_APPROVAL', 'SAVING')
                OR (status='PENDING_REVIEW' AND (project_id IS NOT NULL OR EXISTS(
                    SELECT 1 FROM task_step s WHERE s.task_id=task.id
                    AND s.kind IN ('SKILL_CHANGE','SKILL_SCRIPT') AND s.status='PENDING_REVIEW'))))
            ORDER BY created_at, rowid
            """, String.class, agentId, conversationId, conversationId);
    }

    /** 同一 ID 的资料、记忆或会话在数量不变时也可能发生调整，必须重新预览。 */
    public void invalidatePreview(String agentId) {
        previews.remove(agentId);
    }

    /** 仅说明逻辑删除范围，目录相对于平台数据根目录，从不根据客户端传入路径操作文件。 */
    public record DeletionPreview(String agentId, String name, long conversationCount, long messageCount,
                                  long memoryCount, long taskCount, long monitorRuleCount, long experienceCount,
                                  long checkpointCount, long continuationCount, int activeTaskCount, List<String> activeTaskIds,
                                  String directory, String impact, String deletionToken, long expiresAt,
                                  int privateSkillCount, long linkedSkillCount, int publicPreferenceCount,
                                  List<SkillCleanup.Entry> privateSkills, @JsonIgnore SkillCleanup.Owner cleanupScope) {
        @Override
        public String toString() {
            return "DeletionPreview[agentId=" + agentId + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** 即使存在活动任务也返回影响清单。只有最后确认时才检查是否允许删除。 */
    @Transactional
    public DeletionPreview preview(String agentId) {
        Agent agent = get(agentId);
        long now = clock.millis();
        previews.values().removeIf(value -> value.expiresAt() <= now);
        DeletionPreview preview = scope(agent, UUID.randomUUID().toString(), now + PREVIEW_TTL);
        previews.put(agentId, preview);
        return preview;
    }

    /** 包含归档会话及其消息，只统计同一个角色的记录，避免多表展开后重复计数。 */
    private DeletionPreview scope(Agent agent, String token, long expiresAt) {
        List<String> active = activeTaskIds(agent.id(), null);
        var skills = SkillCleanup.owner(jdbc, agent.id());
        String impact = DELETION_IMPACT + (skills.needsReview()
            ? "另将删除专属技能版本、角色技能使用记录、脚本日志和产出及公共偏好，保留外部原件和已发布的独立副本。" : "");
        return jdbc.queryForObject("""
            SELECT (SELECT COUNT(*) FROM conversation WHERE agent_id = ?) AS conversations,
                   (SELECT COUNT(*) FROM message m JOIN conversation c ON c.id = m.conversation_id
                    WHERE c.agent_id = ?) AS messages,
                   (SELECT COUNT(*) FROM agent_memory WHERE agent_id = ?) AS memories,
                   (SELECT COUNT(*) FROM task WHERE agent_id = ?) AS tasks,
                   (SELECT COUNT(*) FROM monitor_rule WHERE agent_id = ? AND deleted_at IS NULL) AS rules,
                   (SELECT COUNT(*) FROM agent_experience WHERE agent_id = ?) AS experiences,
                   (SELECT COUNT(*) FROM task_checkpoint p JOIN task t ON p.task_id=t.id
                    WHERE t.agent_id = ?) AS checkpoints,
                   (SELECT COUNT(*) FROM task_continuation c JOIN task t ON c.source_task_id=t.id
                    WHERE t.agent_id = ?) AS continuations
            """, (row, index) -> new DeletionPreview(agent.id(), agent.name(), row.getLong("conversations"),
                row.getLong("messages"), row.getLong("memories"), row.getLong("tasks"), row.getLong("rules"),
                row.getLong("experiences"), row.getLong("checkpoints"), row.getLong("continuations"), active.size(),
                List.copyOf(active), "agents/" + agent.id(), impact, token, expiresAt, skills.privateSkills().size(),
                skills.privateSkills().stream().filter(s -> "LINKED".equals(s.source())).count(),
                skills.preferences().size(), skills.privateSkills(), skills),
            agent.id(), agent.id(), agent.id(), agent.id(), agent.id(), agent.id(), agent.id(), agent.id());
    }

    /** 匹配角色并原子消费单次确认。确认后有任务入队或范围变化时，拒绝执行并要求重新预览。 */
    @Transactional
    public void delete(String agentId, String token) {
        delete(agentId, token, false, null);
    }

    /** 角色隐藏与受管内容的清理清单必须原子提交。实际删除在外层释放数据库连接后执行。 */
    @Transactional
    public String delete(String agentId, String token, boolean reviewed, SkillCleanup cleanup) {
        Agent agent = get(agentId);
        DeletionPreview preview = previews.get(agentId);
        if (preview != null && preview.deletionToken().equals(token) && preview.cleanupScope().needsReview()
            && (!reviewed || cleanup == null)) {
            throw new ApiException(403, "SKILL_ACTION_DENIED", "请先核对本角色专属技能与相关清理范围");
        }
        if (preview == null || !preview.deletionToken().equals(token) || !previews.remove(agentId, preview)
            || preview.expiresAt() <= clock.millis()) {
            throw new ApiException(409, "DELETION_PREVIEW_INVALID", "确认标识无效或已过期，请重新预览");
        }
        requireIdle(agentId, null);
        if (!preview.equals(scope(agent, token, preview.expiresAt()))) {
            throw new ApiException(409, "DELETION_SCOPE_CHANGED", "影响范围已变化，请重新预览并确认");
        }
        monitors.deleteAgent(agentId);
        long now = clock.millis();
        jdbc.update("""
            UPDATE agent SET enabled = 0, deleted_at = ?, updated_at = ? WHERE id = ? AND deleted_at IS NULL
            """, now, now, agentId);
        LOG.info("角色已逻辑删除 agentId={}", agentId);
        return cleanup == null ? null : cleanup.stage(agentId, null, preview.impact());
    }
}
