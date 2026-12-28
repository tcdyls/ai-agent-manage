package com.agent.manage.task;

import com.agent.manage.agent.AgentService;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.task.TaskStore.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** 入队、取消、恢复和释放名额时触发。只为取得执行名额的任务创建虚拟线程。 */
final class TaskScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(TaskScheduler.class);
    private final TaskStore store;
    private final QueueState queue;
    private final Events events;
    private final AgentService agents;
    private final BiConsumer<Task, Long> execute;
    private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("agent-task-", 0).factory());
    private volatile boolean closed;
    private volatile long epoch;

    TaskScheduler(TaskStore store, QueueState queue, Events events, AgentService agents, BiConsumer<Task, Long> execute) {
        this.store = store;
        this.queue = queue;
        this.events = events;
        this.agents = agents;
        this.execute = execute;
    }

    long epoch() {
        return epoch;
    }

    boolean expired(long previous) {
        return closed || epoch != previous;
    }

    /** 退出登录和重新授权都使已取出的旧凭据失效。 */
    synchronized void reset(boolean logout) {
        epoch++;
        if (logout) {
            store.cancelQueued();
        }
    }

    /** 与退出清队列互斥，已领取但未发出的旧请求不能在退出后重新排队。 */
    synchronized boolean deferUnsent(Task task, long previous) {
        if (expired(previous)) {
            return false;
        }
        queue.unavailable(true);
        if ("MONITOR".equals(task.sourceType())) {
            return false;
        }
        store.releaseUnsent(task);
        return true;
    }

    synchronized void shutdown() {
        closed = true;
        workers.shutdown();
    }

    /** 收到进程关闭回执后，给工作线程留出落库时间，再由 Spring 关闭连接池。 */
    void awaitTermination() {
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("任务尚未全部退出，重启时将核对未完成的轮次");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** 授权状态读取可能等待网络，不能在调度锁内调用。 */
    void dispatch() {
        long current = epoch;
        if (!closed && !queue.full() && queue.blocker() == null) {
            claimReady(current);
        }
        events.send("task.queue.changed", Map.of("refresh", true));
    }

    /** 串行选取全局最早的可运行队首。模型请求和进程启动不占用此锁。 */
    private synchronized void claimReady(long current) {
        while (!expired(current) && !queue.full()) {
            Task task = store.next(queue.verifiedModels());
            if (task == null || !queue.reserve(task.agentId())) {
                return;
            }
            boolean started = false;
            try {
                if (store.claim(task)) {
                    workers.execute(() -> run(task, current));
                    started = true;
                }
            } finally {
                if (!started) {
                    queue.release(task.agentId());
                }
            }
        }
    }

    private void run(Task task, long current) {
        try {
            execute.accept(task, current);
        } catch (RuntimeException ex) {
            SafeLog.error(LOG, "任务调度失败 agentId=" + task.agentId() + " taskId=" + task.id(), ex);
        } finally {
            queue.release(task.agentId());
            if (!closed) {
                dispatch();
                agents.find(task.agentId()).ifPresent(agent ->
                    events.send("agent.status", Map.of("agentId", agent.id(), "status", agent.status())));
            }
        }
    }
}
