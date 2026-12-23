package com.agent.manage.memory;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 用户在角色详情中维护已经确认的记忆。 */
@RestController
@RequestMapping("/api/agents/{agentId}/memories")
public class MemoryController {
    private final MemoryService memories;

    public MemoryController(MemoryService memories) {
        this.memories = memories;
    }

    /** 返回角色的偏好与决策，未录入时返回空数组。 */
    @GetMapping
    public List<MemoryService.Memory> list(@PathVariable String agentId) {
        return memories.list(agentId);
    }

    /** 新增一条已确认记忆。 */
    @PostMapping
    public MemoryService.Memory create(@PathVariable String agentId, @Valid @RequestBody MemoryService.Input input) {
        return memories.create(agentId, input);
    }

    /** 纠正指定记忆，保留其原有标识和创建时间。 */
    @PutMapping("/{id}")
    public MemoryService.Memory update(@PathVariable String agentId, @PathVariable String id,
                                       @Valid @RequestBody MemoryService.Input input) {
        return memories.update(agentId, id, input);
    }

    /** 删除指定角色的一条记忆。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String agentId, @PathVariable String id) {
        memories.delete(agentId, id);
    }
}
