package com.agent.manage.monitor;

import com.agent.manage.monitor.MonitorEventService.Event;
import com.agent.manage.monitor.MonitorEventService.Filter;
import com.agent.manage.monitor.MonitorEventService.Statistics;
import com.agent.manage.monitor.MonitorRuleService.Definition;
import com.agent.manage.monitor.MonitorRuleService.Detail;
import com.agent.manage.monitor.MonitorRuleService.Page;
import com.agent.manage.monitor.MonitorRuleService.Rule;
import com.agent.manage.monitor.MonitorSampleService.Receipt;
import com.agent.manage.monitor.MonitorSampleService.Sample;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 规则和事件的全局列表仅返回摘要，读取采集上下文及改变规则时按角色校验归属。 */
@RestController
@RequestMapping("/api")
public class MonitorRuleController {
    private final MonitorRuleService rules;
    private final SampleIngress samples;
    private final MonitorEventService events;

    public MonitorRuleController(MonitorRuleService rules, MonitorSampleService samples, MonitorEventService events) {
        this.rules = rules;
        this.samples = new SampleIngress(samples);
        this.events = events;
    }

    /** 查询本机所有可见规则的最新状态。 */
    @GetMapping("/monitor-rules")
    public Page<Rule> list(@RequestParam(required = false) String agentId,
                           @RequestParam(required = false) String status, @RequestParam(required = false) String state,
                           @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return rules.list(agentId, status, state, page, pageSize);
    }

    /** 将监控绑定到指定的已启用角色。 */
    @PostMapping("/monitor-rules")
    public Detail create(@RequestHeader("X-Agent-Id") String agent, @Valid @RequestBody Definition definition) {
        return rules.create(agent, definition);
    }

    /** 读取规则及最后一次有效采样。 */
    @GetMapping("/monitor-rules/{id}")
    public Detail get(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return rules.get(agent, id);
    }

    /** 全量调整监控范围，旧建议同时失效。 */
    @PutMapping("/monitor-rules/{id}")
    public Detail update(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                         @Valid @RequestBody Definition definition) {
        return rules.update(agent, id, definition);
    }

    /** 恢复后用新读数判断，防止将暂停前的样本作为实时数据。 */
    @PostMapping("/monitor-rules/{id}/enable")
    public Detail enable(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return rules.changeStatus(agent, id, "ENABLED");
    }

    /** 暂停监控，保留历史。 */
    @PostMapping("/monitor-rules/{id}/pause")
    public Detail pause(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return rules.changeStatus(agent, id, "PAUSED");
    }

    /** 手动停用规则。 */
    @PostMapping("/monitor-rules/{id}/disable")
    public Detail disable(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return rules.changeStatus(agent, id, "DISABLED");
    }

    /** 逻辑删除并取消后续采集。 */
    @DeleteMapping("/monitor-rules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        rules.delete(agent, id);
    }

    /** 本地采集程序上报一个数值样本，不等待模型处理。 */
    @PostMapping("/monitor-rules/{id}/samples")
    public Receipt sample(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                          @Valid @RequestBody Sample sample) {
        return samples.accept(agent, id, sample);
    }

    /** 按规则查事件，必须先校验路径中的规则所有者。 */
    @GetMapping("/monitor-rules/{id}/events")
    public Page<Event> history(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                               @RequestParam(required = false) String type, @RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int pageSize) {
        rules.get(agent, id);
        return events.list(new Filter(agent, id, type), page, pageSize);
    }

    /** 跨角色查询关键事件，忽略普通采样。 */
    @GetMapping("/monitor-events")
    public Page<Event> events(@ModelAttribute Filter filter, @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int pageSize) {
        return events.list(filter, page, pageSize);
    }

    /** 按事件计数；同一次异常中可同时有预警和升级两条记录。 */
    @GetMapping("/monitor-events/statistics")
    public Statistics statistics(@ModelAttribute Filter filter) {
        return events.statistics(filter);
    }

    /** 返回发生事件时的样本快照，当前状态另查规则详情。 */
    @GetMapping("/monitor-events/{id}")
    public MonitorEventService.Detail event(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return events.get(agent, id);
    }
}
