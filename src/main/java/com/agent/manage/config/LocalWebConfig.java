package com.agent.manage.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/** 只对单机客户端和明确配置的前端 Origin 放行。避免任意网页直接向本机服务提交任务。 */
@Component
public class LocalWebConfig extends OncePerRequestFilter {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost");
    private final String allowedOrigin;

    public LocalWebConfig(@Value("${platform.allowed-origin:}") String allowedOrigin) {
        this.allowedOrigin = allowedOrigin;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        String local = "http://" + request.getServerName() + ":" + request.getLocalPort();
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (!LOOPBACK.contains(request.getServerName()) || request.getServerPort() != request.getLocalPort()
            || (origin != null && !origin.equals(local) && (allowedOrigin.isBlank() || !origin.equals(allowedOrigin)))) {
            response.setStatus(403);
            response.setContentType("application/json");
            response.getWriter().write("{\"code\":\"ORIGIN_DENIED\",\"message\":\"Origin denied\"}");
            return;
        }
        if (origin != null && origin.equals(allowedOrigin)) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.addHeader("Vary", "Origin");
            response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
            response.setHeader("Access-Control-Allow-Headers", "Content-Type, X-Agent-Id, X-Deletion-Token, X-Skill-Review, Last-Event-ID");
            if ("OPTIONS".equals(request.getMethod())) {
                response.setStatus(204);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
