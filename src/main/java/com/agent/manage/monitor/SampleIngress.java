package com.agent.manage.monitor;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.monitor.MonitorSampleService.Receipt;
import com.agent.manage.monitor.MonitorSampleService.Sample;
import com.agent.manage.monitor.MonitorSampleService.Submission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/** 并发上报按到达顺序共用写事务，避免多个采集程序整秒上报时逐次等待磁盘同步。 */
final class SampleIngress {
    private static final Logger LOG = LoggerFactory.getLogger(SampleIngress.class);
    private static final int BATCH_LIMIT = 32;
    private static final long COALESCE_NANOS = TimeUnit.MILLISECONDS.toNanos(8);
    private final MonitorSampleService samples;
    private final ConcurrentLinkedQueue<Entry> pending = new ConcurrentLinkedQueue<>();
    private final ReentrantLock writer = new ReentrantLock(true);

    private record Entry(Submission submission, CompletableFuture<Receipt> response) {
    }

    SampleIngress(MonitorSampleService samples) {
        this.samples = samples;
    }

    /** 同步响应只在事务成功提交后返回，不占用额外工作线程。 */
    Receipt accept(String agent, String rule, Sample sample) {
        Entry own = new Entry(new Submission(agent, rule, sample), new CompletableFuture<>());
        pending.add(own);
        writer.lock();
        try {
            // 同一波采集请求有到达时差，仅队首短暂等待一次，其余请求在此期间入队。
            if (pending.peek() == own) {
                LockSupport.parkNanos(COALESCE_NANOS);
            }
            while (!own.response().isDone()) {
                List<Entry> entries = new ArrayList<>(BATCH_LIMIT);
                Entry entry;
                while (entries.size() < BATCH_LIMIT && (entry = pending.poll()) != null) {
                    entries.add(entry);
                }
                flush(entries);
            }
        } finally {
            writer.unlock();
        }
        try {
            return own.response().join();
        } catch (CompletionException failure) {
            throw (RuntimeException) failure.getCause();
        }
    }

    /** 批内出现业务校验错误时，整批已回滚，拆开处理以隔离错误。未知提交结果绝不重放。 */
    private void flush(List<Entry> entries) {
        if (entries.size() > 1) {
            try {
                var results = samples.acceptTogether(entries.stream().map(Entry::submission).toList());
                for (int i = 0; i < entries.size(); i++) {
                    entries.get(i).response().complete(results.get(i));
                }
                return;
            } catch (ApiException invalid) {
                LOG.debug("监控样本批次校验失败，改为逐条校验 size={} code={}", entries.size(), invalid.code(), invalid);
            } catch (RuntimeException failure) {
                SafeLog.error(LOG, "监控样本批次提交失败 size=" + entries.size(), failure);
                entries.forEach(entry -> entry.response().completeExceptionally(failure));
                return;
            }
        }
        for (Entry entry : entries) {
            Submission item = entry.submission();
            try {
                entry.response().complete(samples.accept(item.agent(), item.ruleId(), item.sample()));
            } catch (RuntimeException failure) {
                entry.response().completeExceptionally(failure);
            }
        }
    }
}
