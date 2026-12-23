package com.agent.manage.memory;

import com.agent.manage.agent.AgentService;
import com.agent.manage.common.ApiException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 仅保存用户主动确认的内容，模型输出不会自动覆盖已有偏好或决策。 */
@Service
public class MemoryService {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryService.class);
    private static final String SELECT_MEMORY = """
        SELECT id, agent_id, kind, content, created_at, updated_at
        FROM agent_memory WHERE agent_id = ?
          AND EXISTS (SELECT 1 FROM agent a WHERE a.id = agent_memory.agent_id AND a.deleted_at IS NULL)
        """;
    private static final RowMapper<Memory> MEMORY_MAPPER = (row, index) -> new Memory(
        row.getString("id"), row.getString("agent_id"), row.getString("kind"), row.getString("content"),
        row.getLong("created_at"), row.getLong("updated_at"));

    private final JdbcTemplate jdbc;
    private final AgentService agents;

    public MemoryService(JdbcTemplate jdbc, AgentService agents) {
        this.jdbc = jdbc;
        this.agents = agents;
    }

    /** 类型限定为长期偏好或已确认的决定。 */
    public record Input(@NotBlank @Pattern(regexp = "PREFERENCE|DECISION") String kind,
                        @NotBlank @Size(max = 4000) String content) {
    }

    /** 记忆时间以 Unix 毫秒表示。 */
    public record Memory(String id, String agentId, String kind, String content, Long createdAt, Long updatedAt) {
    }

    /** 查询指定角色维护的全部长期记忆。 */
    public List<Memory> list(String agentId) {
        return list(agents.get(agentId));
    }

    /** 组装上下文时复用已校验的角色，避免二次读取角色资料。 */
    public List<Memory> list(AgentService.Agent agent) {
        return jdbc.query(SELECT_MEMORY + " ORDER BY created_at, rowid", MEMORY_MAPPER, agent.id());
    }

    /** 记录用户手动添加的记忆，日志只保留定位所需的标识。 */
    @Transactional
    public Memory create(String agentId, Input input) {
        agents.get(agentId);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        jdbc.update("""
            INSERT INTO agent_memory (id, agent_id, kind, content, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """, id, agentId, input.kind(), input.content(), now, now);
        agents.invalidatePreview(agentId);
        LOG.info("已添加角色记忆 agentId={} memoryId={}", agentId, id);
        return new Memory(id, agentId, input.kind(), input.content(), now, now);
    }

    /** 写入条件同时限定记忆与角色，禁止将其他角色的记录改到当前角色下。 */
    @Transactional
    public Memory update(String agentId, String id, Input input) {
        agents.get(agentId);
        int affected = jdbc.update("""
            UPDATE agent_memory SET kind = ?, content = ?, updated_at = ?
            WHERE id = ? AND agent_id = ?
            """, input.kind(), input.content(), System.currentTimeMillis(), id, agentId);
        requireUpdated(affected);
        Memory result = jdbc.queryForObject(SELECT_MEMORY + " AND id = ?", MEMORY_MAPPER, agentId, id);
        agents.invalidatePreview(agentId);
        LOG.info("已纠正角色记忆 agentId={} memoryId={}", agentId, id);
        return result;
    }

    /** 删除仅影响今后注入的长期记忆，历史会话中的原文保持不变。 */
    @Transactional
    public void delete(String agentId, String id) {
        agents.get(agentId);
        requireUpdated(jdbc.update("DELETE FROM agent_memory WHERE id = ? AND agent_id = ?", id, agentId));
        agents.invalidatePreview(agentId);
        LOG.info("已删除角色记忆 agentId={} memoryId={}", agentId, id);
    }

    /** 未命中和不属于当前角色均返回 404，不透露其他角色的记录是否存在。 */
    private static void requireUpdated(int affected) {
        if (affected == 0) {
            throw new ApiException(404, "MEMORY_NOT_FOUND", "记忆不存在");
        }
    }
}
