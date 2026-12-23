package com.agent.manage.model;

import com.agent.manage.model.ModelService.Entry;
import com.agent.manage.model.ModelService.Input;
import com.agent.manage.model.ModelService.Settings;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 模型目录和三级默认设置。单次任务的覆盖项通过任务接口提交。 */
@RestController
@RequestMapping("/api")
public class ModelController {
    private final ModelService models;

    public ModelController(ModelService models) {
        this.models = models;
    }

    /** 读取当前授权代次的目录和各模型验证标记。 */
    @GetMapping("/models")
    public List<Entry> list() {
        return models.models(false);
    }

    /** 主动重读 Codex 目录，保留当前授权下已有的验证记录。 */
    @PostMapping("/models/refresh")
    public List<Entry> refresh() {
        return models.models(true);
    }

    @GetMapping("/model-settings")
    public Settings platform() {
        return models.get(null, null);
    }

    @PutMapping("/model-settings")
    public Settings platform(@Valid @RequestBody Input input) {
        return models.update(null, null, input);
    }

    @GetMapping("/agents/{agentId}/model-settings")
    public Settings agent(@PathVariable String agentId) {
        return models.get(agentId, null);
    }

    @PutMapping("/agents/{agentId}/model-settings")
    public Settings agent(@PathVariable String agentId, @Valid @RequestBody Input input) {
        return models.update(agentId, null, input);
    }

    @GetMapping("/conversations/{id}/model-settings")
    public Settings conversation(@PathVariable String id, @RequestHeader("X-Agent-Id") String agentId) {
        return models.get(agentId, id);
    }

    @PutMapping("/conversations/{id}/model-settings")
    public Settings conversation(@PathVariable String id, @RequestHeader("X-Agent-Id") String agentId,
                                 @Valid @RequestBody Input input) {
        return models.update(agentId, id, input);
    }
}
