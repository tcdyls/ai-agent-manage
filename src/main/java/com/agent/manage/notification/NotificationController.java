package com.agent.manage.notification;

import com.agent.manage.notification.NotificationService.Notice;
import com.agent.manage.notification.NotificationService.Page;
import com.agent.manage.notification.NotificationService.Settings;
import com.agent.manage.notification.NotificationService.Statistics;
import com.agent.manage.notification.NotificationService.Type;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 单账号消息中心，可跨角色查看通知，关联任务的详情与下载仍须单独校验角色。 */
@RestController
@RequestMapping("/api")
public class NotificationController {
    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping("/notifications")
    public Page list(@RequestParam(required = false) String agentId, @RequestParam(required = false) Type type,
                     @RequestParam(required = false) Boolean read, @RequestParam(defaultValue = "1") int page,
                     @RequestParam(defaultValue = "20") int pageSize) {
        return notifications.list(agentId, type, read, page, pageSize);
    }

    @GetMapping("/notifications/statistics")
    public Statistics statistics(@RequestParam(required = false) String agentId,
                                 @RequestParam(required = false) Type type) {
        return notifications.statistics(agentId, type);
    }

    @PostMapping("/notifications/{id}/read")
    public Notice read(@PathVariable String id) {
        return notifications.read(id);
    }

    @PostMapping("/notifications/read-all")
    public Map<String, Integer> readAll() {
        return Map.of("updated", notifications.readAll());
    }

    @GetMapping("/notification-settings")
    public Settings settings() {
        return notifications.settings();
    }

    @PutMapping("/notification-settings")
    public Settings update(@Valid @RequestBody Settings settings) {
        return notifications.update(settings);
    }
}
