package com.veritas.lifecycle;

import com.veritas.scrape.ScrapeScheduler;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 优雅停机协调器（任务 19，design「优雅停机」序列）：
 * SmartLifecycle 最高 phase（停机时最先被调）——
 * ① 停抓取调度（不再产新消息）→ ② producer flush（≤10s）→ ③ 消费者排空
 * （≤30s，未排空留 MQ 重放）→ ④ 按序关闭 producer / ES bulk（排空写队列）/
 * ES client / Redis。每步异常隔离 + 超预算越步，停机不无限阻塞
 * （未完成动作由 MQ 持久化重放兜底，不丢数据）。
 */
public class GracefulShutdownCoordinator implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(GracefulShutdownCoordinator.class);

    private final ScrapeScheduler scrapeScheduler;
    private final List<ShutdownStep> steps;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public GracefulShutdownCoordinator(ScrapeScheduler scrapeScheduler, List<ShutdownStep> steps) {
        this.scrapeScheduler = scrapeScheduler;
        this.steps = List.copyOf(steps);
    }

    /**
     * 停机步骤只读视图（装配顺序断言 / 可观测性用）。
     */
    public List<ShutdownStep> steps() {
        return steps;
    }

    @Override
    public void start() {
        running.set(true);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        LOG.info("优雅停机启动（design 停机序列）：停抓取调度 + {} 个停机步骤", steps.size());
        try {
            scrapeScheduler.stop();
        } catch (Exception e) {
            LOG.warn("停抓取调度失败（继续后续停机步骤）：{}", e.getMessage());
        }
        for (ShutdownStep step : steps) {
            runStep(step);
        }
        LOG.info("优雅停机完成");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * 执行单个停机步骤：动作异常不阻断后续；超预算越步（中断挂起动作）。
     */
    private void runStep(ShutdownStep step) {
        LOG.info("停机步骤 [{}] 开始（预算 {}）", step.name(), step.timeout());
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "shutdown-" + step.name());
            thread.setDaemon(true);
            return thread;
        });
        Future<?> future = executor.submit(() -> {
            try {
                step.action().run();
            } catch (Exception e) {
                LOG.error("停机步骤 [{}] 执行异常（不阻断后续）", step.name(), e);
            }
        });
        try {
            future.get(step.timeout().toMillis(), TimeUnit.MILLISECONDS);
            LOG.info("停机步骤 [{}] 完成", step.name());
        } catch (TimeoutException e) {
            future.cancel(true);
            LOG.warn("停机步骤 [{}] 超预算（{}）——越步继续，未完成动作由 MQ 持久化重放兜底",
                    step.name(), step.timeout());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            LOG.warn("停机步骤 [{}] 被中断——越步继续", step.name());
        } catch (ExecutionException e) {
            LOG.error("停机步骤 [{}] 执行异常（不阻断后续）", step.name(), e.getCause());
        } finally {
            executor.shutdownNow();
        }
    }
}