package com.agent.manage.auth;

import com.agent.manage.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 只向浏览器暴露一次性授权入口和脱敏状态，凭据交换由服务端完成。 */
@RestController
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** 查询当前的登录、套餐授权和真实推理验证状态。 */
    @GetMapping("/api/auth/status")
    public Map<String, Object> status() {
        return auth.status();
    }

    /** 回调用实际监听的本机端口，避免信任客户端传入的 Host 和转发头。 */
    @PostMapping("/api/auth/login")
    public Map<String, Object> login(HttpServletRequest request) {
        return auth.beginLogin(request.getLocalPort());
    }

    /** 消费一次性回调后跳转到不含授权码的状态地址。 */
    @GetMapping("/auth/callback")
    public void callback(@RequestParam MultiValueMap<String, String> params, HttpServletResponse response) {
        if (params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw new ApiException(400, "INVALID_CALLBACK", "授权回调参数重复");
        }
        auth.completeLogin(params.toSingleValueMap());
        response.setStatus(HttpServletResponse.SC_SEE_OTHER);
        response.setHeader("Location", "/api/auth/status");
    }

    /** 清除本机凭据，同时反馈远端会话是否确认撤销。 */
    @PostMapping("/api/auth/logout")
    public Map<String, Object> logout() {
        return auth.logout();
    }
}
