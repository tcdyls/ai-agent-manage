package com.agent.manage.experience;

import com.agent.manage.experience.ExperienceService.Draft;
import com.agent.manage.experience.ExperienceService.Experience;
import com.agent.manage.experience.ExperienceService.Page;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 角色下查询经验列表，所有操作均从具体任务定位来源。 */
@RestController
@RequestMapping("/api")
public class ExperienceController {
    private final ExperienceService experiences;

    public ExperienceController(ExperienceService experiences) {
        this.experiences = experiences;
    }

    /** 确认只引用已保存的版本，禁止确认时同时改动正文。 */
    public record Confirmation(@NotBlank String experienceId,
                               @NotNull @Positive @JsonDeserialize(using = ExperienceService.VersionReader.class)
                               Integer version) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("确认只能提交经验标识与版本号");
        }
    }

    /** 角色路径与长期记忆列表一致，支持按确认状态过滤。 */
    @GetMapping("/agents/{id}/experiences")
    public Page list(@PathVariable String id, @RequestParam(required = false) String status,
                     @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return experiences.list(id, status, page, pageSize);
    }

    /** 根据来源任务读取当前草稿或确认结果。 */
    @GetMapping("/tasks/{id}/experience")
    public Experience get(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return experiences.get(agent, id);
    }

    /** 首次保存和修改均生成需要用户确认的草稿。 */
    @PutMapping("/tasks/{id}/experience")
    public Experience save(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                           @Valid @RequestBody Draft input) {
        return experiences.save(agent, id, input);
    }

    /** 同一草稿可安全重复确认。 */
    @PostMapping("/tasks/{id}/experience/confirm")
    public Experience confirm(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                              @Valid @RequestBody Confirmation input) {
        return experiences.confirm(agent, id, input.experienceId(), input.version());
    }

    /** 删除后停止在新请求中注入本条经验。 */
    @DeleteMapping("/tasks/{id}/experience")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        experiences.delete(agent, id);
    }
}
