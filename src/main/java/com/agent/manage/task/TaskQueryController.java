package com.agent.manage.task;

import com.agent.manage.task.TaskQueryService.Filter;
import com.agent.manage.task.TaskQueryService.Page;
import com.agent.manage.task.TaskQueryService.Result;
import com.agent.manage.task.TaskQueryService.Statistics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 任务中心可跨角色查看摘要，读取结果正文时必须明确角色并核验归属。 */
@RestController
@RequestMapping("/api/tasks")
public class TaskQueryController {
    private final TaskQueryService queries;

    public TaskQueryController(TaskQueryService queries) {
        this.queries = queries;
    }

    /** 按任务创建时间倒序分页。 */
    @GetMapping
    public Page list(@ModelAttribute Filter filter, @RequestParam(defaultValue = "1") int page,
                     @RequestParam(defaultValue = "20") int pageSize) {
        return queries.list(filter, page, pageSize);
    }

    /** 状态统计与列表使用相同筛选条件，不受页码影响。 */
    @GetMapping("/statistics")
    public Statistics statistics(@ModelAttribute Filter filter) {
        return queries.statistics(filter);
    }

    /** 查看指定角色已有的完整任务输入与已保存回复，不启动模型。 */
    @GetMapping("/{id}/result")
    public Result result(@RequestHeader("X-Agent-Id") String agentId, @PathVariable String id) {
        return queries.result(agentId, id);
    }
}
