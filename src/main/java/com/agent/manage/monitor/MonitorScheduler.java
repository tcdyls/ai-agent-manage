package com.agent.manage.monitor;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/** 本机独立的时效检查，即使没有任何上报或模型不可用也会发现采集中断。 */
@Component
public class MonitorScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(MonitorScheduler.class);
    private final JdbcTemplate jdbc;
    private final MonitorSampleService samples;

    public MonitorScheduler(JdbcTemplate jdbc, MonitorSampleService samples) {
        this.jdbc = jdbc;
        this.samples = samples;
    }

    /** 仅恢复本地状态。停机期间已过期的读数标为断流，不补发提醒或用旧样本请求模型。 */
    @PostConstruct
    void recover() {
        int count = jdbc.update("""
            UPDATE monitor_state SET state=CASE WHEN valid_until<=? THEN 'STALE' ELSE 'WAITING_DATA' END
            WHERE rule_id IN (SELECT id FROM monitor_rule WHERE status='ENABLED' AND deleted_at IS NULL)
            """, System.currentTimeMillis());
        LOG.info("监控规则已恢复，等待新数据 count={}", count);
    }

    private record Due(String agent, String id) {
    }

    /** 查询已到期项后释放数据库连接，逐条短事务复核，避免一个规则失败影响其他规则。 */
    @Scheduled(fixedDelay = 1000)
    void check() {
        long now = System.currentTimeMillis();
        List<Due> due = jdbc.query("""
            SELECT r.agent_id,r.id FROM monitor_rule r JOIN monitor_state s ON s.rule_id=r.id
            JOIN agent a ON a.id=r.agent_id
            WHERE a.deleted_at IS NULL AND r.deleted_at IS NULL AND r.status<>'EXPIRED'
            AND (r.stop_at<=? OR (r.status='ENABLED' AND s.state<>'STALE' AND s.valid_until<=?))
            """, (rs, index) -> new Due(rs.getString("agent_id"), rs.getString("id")), now, now);
        for (Due rule : due) {
            try {
                samples.checkDeadline(rule.agent(), rule.id());
            } catch (RuntimeException failure) {
                // 从扫描到复核之间允许用户逻辑删除规则。
                if (!(failure instanceof ApiException known && known.status() == 404)) {
                    SafeLog.error(LOG, "监控时效检查失败 ruleId=" + rule.id(), failure);
                }
            }
        }
    }
}
