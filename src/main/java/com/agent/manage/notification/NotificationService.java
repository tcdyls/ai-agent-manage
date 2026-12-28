package com.agent.manage.notification;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.task.TaskStore.Task;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 任务与站内消息同事务写入。实时事件和 Windows 通知只能在事务成功提交后发出。 */
@Service
public class NotificationService {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationService.class);
    private static final String VISIBLE = """
        WHERE (agent_id IS NULL OR agent_id IN (SELECT id FROM agent WHERE deleted_at IS NULL))
        AND (rule_id IS NULL OR rule_id IN (SELECT id FROM monitor_rule WHERE deleted_at IS NULL))
        """;
    private static final String SELECT = """
        SELECT id, type, agent_id, conversation_id, task_id, approval_id, artifact_id, title, content,
               created_at, read_at IS NOT NULL AS read, read_at, desktop_status, rule_id, event_id, advice_id, handoff_id
        FROM notification
        """ + VISIBLE;
    private static final DataClassRowMapper<Notice> MAPPER = new DataClassRowMapper<>(Notice.class);
    private final JdbcTemplate jdbc;
    private final Events events;
    private final WindowsNotificationService desktop;

    public NotificationService(JdbcTemplate jdbc, Events events, WindowsNotificationService desktop) {
        this.jdbc = jdbc;
        this.events = events;
        this.desktop = desktop;
    }

    /** 同一套模板供站内消息与桌面提醒使用，避免透传用户输入、模型输出或第三方错误详情。 */
    public enum Type {
        TASK_COMPLETED("任务已完成", "请在任务详情中查看结果。"),
        TASK_FAILED("任务执行失败", "请先检查失败原因与已保存的进度。"),
        TASK_INTERRUPTED("任务已中断", "请在任务详情中查看已保存的回复。"),
        TASK_CANCELLED("任务已取消", "可在任务详情中查看取消原因。"),
        APPROVAL_REQUIRED("有操作待确认", "请核对待执行操作、影响范围和验证方式。"),
        REVIEW_REQUIRED("执行结果待核对", "请检查已有结果，避免重复操作。"),
        AUTH_REQUIRED("需要重新授权", "请重新登录 ChatGPT 并验证模型。"),
        USAGE_LIMIT("套餐用量受限", "请检查套餐用量，额度恢复后重新验证模型。"),
        MONITOR_WARNING("监控预警", "指标已达到预警条件，请查看当前读数。"),
        MONITOR_CRITICAL("严重预警", "指标已达到严重预警条件，请查看当前读数。"),
        MONITOR_RECOVERED("监控恢复", "指标已恢复，请以最新读数为准。"),
        MONITOR_STALE("监控中断", "数据已过期，请检查数据来源。"),
        ADVICE_READY("策略建议已生成", "请查看建议并核对当前状态。"),
        ADVICE_FAILED("策略分析失败", "请检查策略建议详情。"),
        HANDOFF_CREATED("交接任务已创建", "请在目标任务中查看执行进度。");

        private final String title;
        private final String content;

        Type(String title, String content) {
            this.title = title;
            this.content = content;
        }
    }

    public record Notice(String id, String type, String agentId, String conversationId, String taskId,
                         String approvalId, String artifactId, String title, String content, long createdAt,
                         boolean read, Long readAt, String desktopStatus, String ruleId, String eventId,
                         String adviceId, String handoffId) {
    }

    public record Page(List<Notice> items, int page, int pageSize, long total) {
    }

    public record Statistics(long total, long unread, long read) {
    }

    public record Settings(@NotNull Boolean desktopEnabled, @NotNull Boolean taskCompleted,
                           @NotNull Boolean taskFailed, @NotNull Boolean taskInterrupted,
                           @NotNull Boolean approvalRequired, @NotNull Boolean reviewRequired,
                           @NotNull Boolean authRequired) {
        /** 中断和取消共用开关，账号与用量异常共用开关，均不影响站内消息。 */
        boolean allows(Type type) {
            return desktopEnabled && switch (type) {
                case TASK_COMPLETED -> taskCompleted;
                case TASK_FAILED -> taskFailed;
                case TASK_INTERRUPTED, TASK_CANCELLED -> taskInterrupted;
                case APPROVAL_REQUIRED -> approvalRequired;
                case REVIEW_REQUIRED -> reviewRequired;
                case AUTH_REQUIRED, USAGE_LIMIT -> authRequired;
                // 监控提醒还需满足单条规则开关。交接创建仅在站内提示，目标任务终态沿用原开关。
                case MONITOR_WARNING, MONITOR_CRITICAL, MONITOR_RECOVERED, MONITOR_STALE, ADVICE_READY,
                     ADVICE_FAILED -> true;
                case HANDOFF_CREATED -> false;
            };
        }
    }

    /** 审批按审批版本、核对按任务、结束按任务去重，迟到回调还需匹配实际状态。 */
    @Transactional
    public void task(String taskId, String status, String approvalId, String artifactId) {
        Type type = switch (status) {
            case "WAITING_APPROVAL" -> Type.APPROVAL_REQUIRED;
            case "PENDING_REVIEW" -> Type.REVIEW_REQUIRED;
            case "COMPLETED" -> Type.TASK_COMPLETED;
            case "FAILED" -> Type.TASK_FAILED;
            case "INTERRUPTED" -> Type.TASK_INTERRUPTED;
            case "CANCELLED" -> Type.TASK_CANCELLED;
            default -> null;
        };
        if (type == null) {
            return;
        }
        String key = switch (type) {
            case APPROVAL_REQUIRED -> "approval:" + approvalId;
            case REVIEW_REQUIRED -> "review:" + taskId;
            default -> "end:" + taskId;
        };
        String id = UUID.randomUUID().toString();
        int inserted = jdbc.update("""
            INSERT INTO notification(id,event_key,type,agent_id,conversation_id,task_id,approval_id,artifact_id,
                                     title,content,created_at,desktop_status)
            SELECT ?,?,?,t.agent_id,t.conversation_id,t.id,?,?,?,?,?,?
            FROM task t JOIN agent a ON a.id=t.agent_id
            WHERE t.id=? AND t.status=? AND a.deleted_at IS NULL
            ON CONFLICT(event_key) DO NOTHING
            """, id, key, type.name(), approvalId, artifactId, type.title, type.content,
            System.currentTimeMillis(), desktopStatus(type), taskId, status);
        if (inserted == 1) {
            created(get(id));
        }
    }

    /** 重启后批量登记本次待核对通知，沿用任务去重键，提交后才投递。 */
    @Transactional
    public void reviews(String approvalIds) {
        Type type = Type.REVIEW_REQUIRED;
        jdbc.query("""
            INSERT INTO notification(id,event_key,type,agent_id,conversation_id,task_id,approval_id,
                                     title,content,created_at,desktop_status)
            SELECT lower(hex(randomblob(16))),'review:' || t.id,?,t.agent_id,t.conversation_id,t.id,r.id,?,?,?,?
            FROM approval_request r JOIN task t ON t.id=r.task_id JOIN agent a ON a.id=t.agent_id
            WHERE r.id IN (SELECT value FROM json_each(?)) AND a.deleted_at IS NULL AND t.status='PENDING_REVIEW'
            ON CONFLICT(event_key) DO NOTHING
            RETURNING id,type,agent_id,conversation_id,task_id,approval_id,artifact_id,title,content,created_at,
                      read_at IS NOT NULL AS read,read_at,desktop_status,rule_id,event_id,advice_id,handoff_id
            """, MAPPER, type.name(), type.title, type.content, System.currentTimeMillis(), desktopStatus(type),
            approvalIds).forEach(this::created);
    }

    /** 先保存本地告警。策略处理失败或不可用不影响已经提交的监控事件。 */
    @Transactional
    public void monitor(String ruleId, String eventId, String adviceId, String type) {
        Type kind = Type.valueOf(type);
        String id = UUID.randomUUID().toString();
        String key = type + ":" + (adviceId == null ? eventId : adviceId);
        int inserted = jdbc.update("""
            INSERT INTO notification(id,event_key,type,agent_id,conversation_id,task_id,title,content,created_at,
                                     desktop_status,rule_id,event_id,advice_id)
            SELECT ?,?,?,r.agent_id,t.conversation_id,t.id,?,?,?,
                   CASE WHEN r.desktop_enabled=1 THEN ? ELSE 'DISABLED' END,r.id,e.id,d.id
            FROM monitor_rule r JOIN monitor_event e ON e.rule_id=r.id
            LEFT JOIN monitor_advice d ON d.event_id=e.id AND d.id=?
            LEFT JOIN task t ON t.id=d.task_id
            WHERE r.id=? AND e.id=? AND r.deleted_at IS NULL AND (? IS NULL OR d.id IS NOT NULL)
            ON CONFLICT(event_key) DO NOTHING
            """, id, key, type, kind.title, kind.content, System.currentTimeMillis(), desktopStatus(kind),
            adviceId, ruleId, eventId, adviceId);
        if (inserted == 1) {
            created(get(id));
        }
    }

    /** 只发送目标任务的引用，不广播任何交接材料。 */
    @Transactional
    public void handoff(Task task) {
        String id = UUID.randomUUID().toString();
        Type kind = Type.HANDOFF_CREATED;
        if (jdbc.update("""
            INSERT INTO notification(id,event_key,type,agent_id,conversation_id,task_id,title,content,created_at,
                                     desktop_status,handoff_id)
            VALUES (?,?,?,?,?,?,?,?,?,'DISABLED',?) ON CONFLICT(event_key) DO NOTHING
            """, id, "handoff:" + task.sourceId(), kind.name(), task.agentId(), task.conversationId(), task.id(),
            kind.title, kind.content, System.currentTimeMillis(), task.sourceId()) == 1) {
            created(get(id));
        }
    }

    /** 仅在账号状态切换时提醒。一次持续的用量异常在重新登录、重启或并行回调时不会反复提示。 */
    @Transactional
    public void auth(String status) {
        if (jdbc.update("UPDATE notification_setting SET auth_state=? WHERE id=1 AND auth_state IS NOT ?",
            status, status) == 0) {
            return;
        }
        Type type = switch (status) {
            case "AUTH_EXPIRED", "PLAN_DENIED" -> Type.AUTH_REQUIRED;
            case "USAGE_LIMIT" -> Type.USAGE_LIMIT;
            default -> null;
        };
        if (type == null) {
            return;
        }
        String id = UUID.randomUUID().toString();
        String content = "PLAN_DENIED".equals(status)
            ? "尚未取得套餐权限，请重新授权并允许使用套餐。" : type.content;
        jdbc.update("""
            INSERT INTO notification(id,event_key,type,title,content,created_at,desktop_status)
            VALUES(?,?,?,?,?,?,?)
            """, id, "auth:" + id, type.name(), type.title, content, System.currentTimeMillis(), desktopStatus(type));
        created(get(id));
    }

    private String desktopStatus(Type type) {
        return settings().allows(type) ? "PENDING" : "DISABLED";
    }

    private void created(Notice notice) {
        afterCommit(() -> {
            LOG.info("站内消息已保存 notificationId={} type={} taskId={}", notice.id(), notice.type(), notice.taskId());
            events.send("notification.created", notice);
            if ("PENDING".equals(notice.desktopStatus())) {
                desktop.submit(notice.id());
            }
        });
    }

    /** 数据已提交时投递失败不能回退任务，也不允许用重跑模型来补发消息。 */
    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    action.run();
                    events.send("notification.count.changed", Map.of("refresh", true));
                } catch (RuntimeException ex) {
                    SafeLog.error(LOG, "消息变更后实时投递异常", ex);
                }
            }
        });
    }

    /** 列表及总数取自同一事务快照，不显示已删除角色的记录。 */
    @Transactional(readOnly = true)
    public Page list(String agentId, Type type, Boolean read, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页可查询 1 到 100 条通知");
        }
        List<Object> args = new ArrayList<>();
        String filters = filters(agentId, type, args);
        if (read != null) {
            filters += read ? " AND read_at IS NOT NULL" : " AND read_at IS NULL";
        }
        long total = jdbc.queryForObject("SELECT count(*) FROM notification " + VISIBLE + filters,
            Long.class, args.toArray());
        args.add(pageSize);
        args.add((long) (page - 1) * pageSize);
        List<Notice> items = jdbc.query(SELECT + filters + " ORDER BY created_at DESC,rowid DESC LIMIT ? OFFSET ?",
            MAPPER, args.toArray());
        return new Page(items, page, pageSize, total);
    }

    /** 统计按角色与类型筛选，已读和未读一起返回。 */
    public Statistics statistics(String agentId, Type type) {
        List<Object> args = new ArrayList<>();
        return jdbc.queryForObject("SELECT count(*),count(read_at) FROM notification "
            + VISIBLE + filters(agentId, type, args), (row, index) -> {
                long total = row.getLong(1);
                long read = row.getLong(2);
                return new Statistics(total, total - read, read);
            }, args.toArray());
    }

    private String filters(String agentId, Type type, List<Object> args) {
        String sql = "";
        if (agentId != null && !agentId.isBlank()) {
            sql += " AND agent_id=?";
            args.add(agentId);
        }
        if (type != null) {
            sql += " AND type=?";
            args.add(type.name());
        }
        return sql;
    }

    private Notice get(String id) {
        return jdbc.query(SELECT + " AND id=?", MAPPER, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "NOTIFICATION_NOT_FOUND", "消息不存在"));
    }

    /** 同一条通知重复标记时保留首次阅读时间。 */
    @Transactional
    public Notice read(String id) {
        int updated = jdbc.update("UPDATE notification SET read_at=? " + VISIBLE + " AND id=? AND read_at IS NULL",
            System.currentTimeMillis(), id);
        Notice notice = get(id);
        if (updated == 1) {
            afterCommit(() -> events.send("notification.read", Map.of("id", id)));
        }
        return notice;
    }

    /** 全部已读仅作用于当前可见的未读消息。 */
    @Transactional
    public int readAll() {
        int updated = jdbc.update("UPDATE notification SET read_at=? " + VISIBLE + " AND read_at IS NULL",
            System.currentTimeMillis());
        if (updated > 0) {
            afterCommit(() -> events.send("notification.read", Map.of("all", true)));
        }
        return updated;
    }

    public Settings settings() {
        return jdbc.queryForObject("""
            SELECT desktop_enabled,task_completed,task_failed,task_interrupted,approval_required,
                   review_required,auth_required FROM notification_setting WHERE id=1
            """, new DataClassRowMapper<>(Settings.class));
    }

    /** 本机共用一份设置。仅对后续消息生效，不补发历史提醒。 */
    @Transactional
    public Settings update(Settings settings) {
        jdbc.update("""
            UPDATE notification_setting SET desktop_enabled=?,task_completed=?,task_failed=?,task_interrupted=?,
                approval_required=?,review_required=?,auth_required=? WHERE id=1
            """, settings.desktopEnabled(), settings.taskCompleted(), settings.taskFailed(), settings.taskInterrupted(),
            settings.approvalRequired(), settings.reviewRequired(), settings.authRequired());
        LOG.info("已更新通知设置 desktopEnabled={}", settings.desktopEnabled());
        return settings;
    }
}
