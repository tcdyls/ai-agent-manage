package com.agent.manage.conversation;

import com.agent.manage.agent.AgentService;
import com.agent.manage.common.ApiException;
import com.agent.manage.memory.MemoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 管理本地会话和上下文。任务发起时才需要模型授权或启动 Codex。 */
@Service
public class ConversationService {
    private static final Logger LOG = LoggerFactory.getLogger(ConversationService.class);
    /** 最近任务的编号和状态必须来自同一行。同毫秒提交时按入库顺序区分。 */
    private static final String SELECT_CONVERSATION = """
        SELECT c.id, c.agent_id, c.title, c.project_id, p.name AS project_name, c.thread_id, c.created_at, c.updated_at, c.archived_at,
               t.id AS last_task_id, t.status AS last_task_status
        FROM conversation c JOIN agent a ON a.id = c.agent_id AND a.deleted_at IS NULL
        LEFT JOIN project p ON p.id=c.project_id
        LEFT JOIN task t ON t.rowid = (
            SELECT candidate.rowid FROM task candidate
            WHERE candidate.conversation_id = c.id AND candidate.agent_id = c.agent_id
            ORDER BY candidate.created_at DESC, candidate.rowid DESC LIMIT 1
        )
        WHERE c.agent_id = ?
        """;
    private static final RowMapper<Conversation> CONVERSATION_MAPPER = (row, index) -> {
        Long archivedAt = row.getObject("archived_at") == null ? null : row.getLong("archived_at");
        return new Conversation(row.getString("id"), row.getString("agent_id"), row.getString("title"),
            row.getString("thread_id"), row.getString("last_task_id"), row.getString("last_task_status"),
            row.getLong("created_at"), row.getObject("updated_at") == null ? null : row.getLong("updated_at"),
            archivedAt != null, archivedAt, row.getString("project_id"), row.getString("project_name"));
    };

    private final JdbcTemplate jdbc;
    private final AgentService agents;
    private final MemoryService memories;

    public ConversationService(JdbcTemplate jdbc, AgentService agents, MemoryService memories) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.memories = memories;
    }

    /** 新会话没有线程和任务，归档不改变原线程或历史消息。 */
    public record Conversation(String id, String agentId, String title, String threadId, String lastTaskId,
                               String lastTaskStatus, Long createdAt, Long updatedAt, Boolean archived, Long archivedAt,
                               String projectId, String projectName) {
    }

    /** id 作为翻页游标，以字符串返回以避免 JavaScript 的整数精度损失。 */
    public record Message(String id, String conversationId, String taskId, String role, String content,
                          Long createdAt) {
    }

    /** 保持默认查询仅返回未归档会话。 */
    public List<Conversation> list(String agentId, int limit, int offset) {
        return list(agentId, false, limit, offset);
    }

    /** 按最近更新时间排序，迁移前没有更新时间的会话沿用创建时间。 */
    @Transactional
    public List<Conversation> list(String agentId, boolean archived, int limit, int offset) {
        return list(agentId, archived, limit, offset, null);
    }

    @Transactional(readOnly = true)
    public List<Conversation> list(String agentId, boolean archived, int limit, int offset, String projectId) {
        agents.get(agentId);
        return jdbc.query(SELECT_CONVERSATION + """
            AND (c.archived_at IS NOT NULL) = ? AND (? IS NULL OR c.project_id=?)
            ORDER BY COALESCE(c.updated_at, c.created_at) DESC, c.rowid DESC LIMIT ? OFFSET ?
            """, CONVERSATION_MAPPER, agentId, archived, projectId, projectId, limit, offset);
    }

    /** 新会话由后端分配标识，不接受外部指定的 Codex 线程。 */
    @Transactional
    public Conversation create(String agentId, String title) {
        return create(agentId, title, null);
    }

    /** 项目在创建时绑定，后续不能把已有线程改绑到别的目录。 */
    @Transactional
    public Conversation create(String agentId, String title, String projectId) {
        agents.requireEnabled(agentId);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO conversation (id, agent_id, title, created_at, updated_at, project_id) VALUES (?, ?, ?, ?, ?, ?)",
            id, agentId, title.strip(), now, now, projectId);
        agents.invalidatePreview(agentId);
        LOG.info("已创建本地会话 agentId={} conversationId={}", agentId, id);
        return get(agentId, id);
    }

    /** 按角色核对本地会话，已删除角色的历史不可从直接路径重新访问。 */
    private Conversation get(String agentId, String id) {
        return jdbc.query(SELECT_CONVERSATION + " AND c.id = ?", CONVERSATION_MAPPER, agentId, id)
            .stream().findFirst().orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "会话不存在"));
    }

    /** 只修改显示标题，归档会话需要先取消归档。 */
    @Transactional
    public Conversation rename(String agentId, String id, String title) {
        if (get(agentId, id).archived()) {
            throw new ApiException(409, "CONVERSATION_ARCHIVED", "会话已归档，请先取消归档");
        }
        jdbc.update("UPDATE conversation SET title = ?, updated_at = ? WHERE id = ? AND agent_id = ?",
            title.strip(), System.currentTimeMillis(), id, agentId);
        agents.invalidatePreview(agentId);
        LOG.info("已更新会话标题 agentId={} conversationId={}", agentId, id);
        return get(agentId, id);
    }

    /** 限定当前会话检查活动任务，其他会话仍可正常运行。 */
    @Transactional
    public Conversation archive(String agentId, String id, boolean archived) {
        Conversation current = get(agentId, id);
        if (current.archived() == archived) {
            return current;
        }
        if (archived) {
            agents.requireIdle(agentId, id);
        }
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE conversation SET archived_at = ?, updated_at = ? WHERE id = ? AND agent_id = ?",
            archived ? now : null, now, id, agentId);
        agents.invalidatePreview(agentId);
        LOG.info("已更新会话归档状态 agentId={} conversationId={} archived={}", agentId, id, archived);
        return get(agentId, id);
    }

    /** 只有本角色新会话可以返回 null。跨角色或不存在的会话必须中止处理，不能当成新会话。 */
    public String requireOwned(String agentId, String conversationId) {
        return get(agentId, conversationId).threadId();
    }

    /** 断线后按消息 ID 递增补读，时间戳相同的多条消息不会互相覆盖。 */
    @Transactional
    public List<Message> messages(String agentId, String conversationId, int limit, long afterId) {
        requireOwned(agentId, conversationId);
        return jdbc.query("""
            SELECT id, conversation_id, task_id, role, content, created_at
            FROM message WHERE conversation_id = ? AND id > ? ORDER BY id LIMIT ?
            """, (row, index) -> new Message(row.getString("id"), row.getString("conversation_id"),
                row.getString("task_id"), row.getString("role"), row.getString("content"),
                row.getLong("created_at")), conversationId, afterId, limit);
    }

    /** 每轮重新组装当前角色的已确认资料。历史对话仅由原线程恢复，进度只属于指定任务。 */
    @Transactional
    public String context(String agentId) {
        var agent = agents.requireEnabled(agentId);
        StringBuilder context = new StringBuilder()
            .append("当前角色：").append(agent.name())
            .append("\n职责：").append(agent.description())
            .append("\n角色设定：").append(agent.prompt())
            .append("\n当前已确认的长期记忆（以本次提供的清单为准）：\n");
        for (var memory : memories.list(agent)) {
            context.append("PREFERENCE".equals(memory.kind()) ? "偏好：" : "决定：")
                .append(memory.content()).append('\n');
        }
        return context.toString();
    }
}
