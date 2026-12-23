package com.agent.manage.advice;

import com.agent.manage.advice.AdviceService.Advice;
import com.agent.manage.advice.AdviceService.Filter;
import com.agent.manage.advice.AdviceService.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 允许跨角色筛选历史，查看具体建议和要求分析时必须核对所属角色。 */
@RestController
@RequestMapping("/api")
public class AdviceController {
    private final AdviceService service;

    public AdviceController(AdviceService service) {
        this.service = service;
    }

    /** 以建议生成请求为单位分页，手动重试保留原记录。 */
    @GetMapping("/monitor-advices")
    public Page list(@ModelAttribute Filter filter, @RequestParam(defaultValue = "1") int page,
                     @RequestParam(defaultValue = "20") int pageSize) {
        return service.list(filter, page, pageSize);
    }

    /** 返回建议状态、来源、有效性和分析耗时。 */
    @GetMapping("/monitor-advices/{id}")
    public Advice detail(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return service.detail(agent, id);
    }

    /** 手动分析只接受事件标识，不允许覆盖已核验的监控指标和采集时间。 */
    @PostMapping("/monitor-events/{id}/analyze")
    public Advice analyze(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return service.analyze(agent, id);
    }
}
