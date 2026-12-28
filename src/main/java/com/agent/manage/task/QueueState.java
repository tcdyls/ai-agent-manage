package com.agent.manage.task;

import com.agent.manage.auth.AuthService;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/** 仅维护已占用的两个执行名额。队列及任务顺序以 SQLite 为准，验证请求也占一个名额。 */
@Component
public class QueueState {
    private static final int CAPACITY = 2;
    private final Set<String> occupied = new HashSet<>();
    private final AuthService auth;
    private volatile boolean unavailable;

    public QueueState(AuthService auth) {
        this.auth = auth;
    }

    synchronized boolean reserve(String agent) {
        return occupied.size() < CAPACITY && occupied.add(agent);
    }

    synchronized void release(String agent) {
        occupied.remove(agent);
    }

    synchronized boolean full() {
        return occupied.size() >= CAPACITY;
    }

    /** 换取凭据的网络故障不消耗未执行的任务，等待下一次成功授权或提交唤醒。 */
    void unavailable(boolean value) {
        unavailable = value;
    }

    Set<String> verifiedModels() {
        return auth.verifiedModels();
    }

    String blocker() {
        return switch (String.valueOf(auth.status().get("status"))) {
            case "READY" -> unavailable ? "MODEL_UNAVAILABLE" : null;
            case "USAGE_LIMIT" -> "USAGE_LIMIT";
            case "UNVERIFIED" -> "MODEL_UNAVAILABLE";
            default -> "AUTH_REQUIRED";
        };
    }

    /** 仅对 QUEUED 计算。暂停优先于授权和资源限制，已占用角色的后续请求不能插队。 */
    public String reason(String agentId, boolean paused, int position, String blockedBy) {
        return reason(agentId, paused, position, blockedBy, null);
    }

    public String reason(String agentId, boolean paused, int position, String blockedBy, String model) {
        if (paused) {
            return "RESTART_PAUSED";
        }
        if (blockedBy != null) {
            return blockedBy;
        }
        String blocked = blocker();
        if (blocked != null) {
            return blocked;
        }
        if (model != null && !auth.isVerified(model)) {
            return "MODEL_UNAVAILABLE";
        }
        synchronized (this) {
            if (position > 1 || occupied.contains(agentId)) {
                return "AGENT_BUSY";
            }
            return full() ? "GLOBAL_LIMIT" : null;
        }
    }
}
