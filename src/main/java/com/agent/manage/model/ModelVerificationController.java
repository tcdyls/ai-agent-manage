package com.agent.manage.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 只有用户主动提交的明确模型清单可以启动批量推理，查询进度不发起请求。 */
@RestController
@RequestMapping("/api/models")
public class ModelVerificationController {
    private final ModelVerificationService verification;

    public ModelVerificationController(ModelVerificationService verification) {
        this.verification = verification;
    }

    public record Request(@NotEmpty List<@NotBlank @Size(max = 128) String> models) {
    }

    @PostMapping("/verify-batch")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ModelVerificationService.Job submit(@Valid @RequestBody Request request) {
        return verification.submit(request.models());
    }

    @GetMapping("/verification-jobs/{id}")
    public ModelVerificationService.Job detail(@PathVariable String id) {
        return verification.detail(id);
    }
}
