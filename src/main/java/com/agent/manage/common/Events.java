package com.agent.manage.common;

import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/** 每个浏览器连接独立发送，慢连接不能阻塞 Codex 读取或任务状态落库。断线后以数据库为准。 */
@RestController
public class Events {
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();

    private static final class Subscriber {
        final SseEmitter emitter = new SseEmitter(0L);
        final ArrayBlockingQueue<SseEmitter.SseEventBuilder> queue = new ArrayBlockingQueue<>(256);
    }

    @GetMapping(path = "/api/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe() {
        Subscriber client = new Subscriber();
        subscribers.add(client);
        Thread worker = Thread.ofVirtual().name("sse-client").unstarted(() -> write(client));
        client.emitter.onCompletion(() -> {
            subscribers.remove(client);
            worker.interrupt();
        });
        client.queue.offer(SseEmitter.event().comment("connected"));
        worker.start();
        return client.emitter;
    }

    /** 仅推送公开字段，不发送授权信息或模型输入上下文。 */
    public void send(String event, Object payload) {
        for (Subscriber client : subscribers) {
            offer(client, SseEmitter.event().name(event).data(payload, MediaType.APPLICATION_JSON));
        }
    }

    @Scheduled(fixedDelay = 15000)
    void heartbeat() {
        for (Subscriber client : subscribers) {
            offer(client, SseEmitter.event().comment("alive"));
        }
    }

    private void offer(Subscriber client, SseEmitter.SseEventBuilder data) {
        if (!client.queue.offer(data)) {
            // complete 与 send 共用写锁。慢连接由其专用发送线程关闭，不在业务线程等待。
            subscribers.remove(client);
        }
    }

    private void write(Subscriber client) {
        try {
            while (subscribers.contains(client)) {
                client.emitter.send(client.queue.take());
            }
            client.emitter.complete();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalStateException disconnected) {
            // 容器负责结束断开的 HTTP 请求，不能据此中断模型任务。
        } finally {
            subscribers.remove(client);
        }
    }
}
