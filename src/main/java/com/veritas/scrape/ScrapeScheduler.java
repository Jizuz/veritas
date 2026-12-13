package com.veritas.scrape;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.MetricTarget;
import com.veritas.discovery.TargetRegistry;
import com.veritas.mq.MetricProducer;
import com.veritas.scrape.parser.ParsedSample;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;

/**
 * 抓取调度器（tasks.md 任务12：30s 周期调度 + 分片过滤 + 单目标异常不中断 + 热开关）。
 *
 * <p>每轮（runOnce）：注册表快照（内含 hash 分片过滤）→ 健康状态机过滤 → 并行抓取
 * （Scraper 单目标超时隔离）→ 成功样本逐条投 MQ（producer 缺席时计数丢弃，不外抛）；
 * 整轮 catch-all（runOnceSafely）记日志计数，绝不中断下一轮（spec「采集停摆业务零感知」）。
 *
 * <p>生命周期：SmartLifecycle 高 phase（停机序列最先停调度，任务19 扩展完整序列）；
 * 自建单线程 daemon 调度池「veritas-scrape-scheduler」，与消费/查询池隔离；
 * {@code veritas.scrape.enabled=false} 热开关每轮读取，跳过整轮。
 */
public class ScrapeScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ScrapeScheduler.class);

    private final TargetRegistry targetRegistry;
    private final Scraper scraper;
    private final TargetHealth targetHealth;
    private final ObjectProvider<MetricProducer> producerProvider;
    private final VeritasProperties properties;
    private final MeterRegistry registry;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ScheduledExecutorService scheduler;

    public ScrapeScheduler(TargetRegistry targetRegistry, Scraper scraper, TargetHealth targetHealth,
                           ObjectProvider<MetricProducer> producerProvider, VeritasProperties properties,
                           MeterRegistry registry) {
        this.targetRegistry = targetRegistry;
        this.scraper = scraper;
        this.targetHealth = targetHealth;
        this.producerProvider = producerProvider;
        this.properties = properties;
        this.registry = registry;
    }

    /**
     * 单轮调度（包级可测）：分片过滤 → 健康过滤 → 抓取 → 投递。
     */
    void runOnce() {
        if (!properties.getScrape().isEnabled()) {
            log.debug("veritas.scrape.enabled=false，跳过本轮采集");
            return;
        }
        List<MetricTarget> mine = targetRegistry.refresh();
        if (mine.isEmpty()) {
            log.debug("本实例无认领目标，跳过本轮采集");
            countRounds(mine);
            return;
        }
        List<MetricTarget> healthy = mine.stream()
                .filter(t -> targetHealth.shouldScrape(t.instanceKey()))
                .toList();
        long start = System.nanoTime();
        List<ScrapeOutcome> outcomes = scraper.scrapeAll(healthy);
        MetricProducer producer = producerProvider.getIfAvailable();
        for (ScrapeOutcome outcome : outcomes) {
            // 解析失败目标保持健康标记（spec「异常场景」：解析失败不进网络失败口径）
            targetHealth.onResult(outcome.target().instanceKey(),
                    outcome.status() != ScrapeOutcome.Status.HTTP_FAILURE);
            if (outcome.successful() && outcome.result() != null) {
                deliver(producer, outcome);
            }
        }
        Timer timer = roundTimer();
        if (timer != null) {
            timer.record(Duration.ofNanos(System.nanoTime() - start));
        }
        countRounds(mine);
    }

    /**
     * 整轮安全包装：任何 Throwable 记日志 + 计数，不中断下一轮。
     */
    void runOnceSafely() {
        try {
            runOnce();
        } catch (Throwable t) {
            if (registry != null) {
                registry.counter("veritas_scrape_round_failures_total").increment();
            }
            log.error("抓取轮异常（已吞掉，不中断下一轮）", t);
        }
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            ScheduledExecutorService service = newScheduler();
            this.scheduler = service;
            service.scheduleWithFixedDelay(this::runOnceSafely, 0,
                    properties.getScrape().getInterval().toMillis(), TimeUnit.MILLISECONDS);
            log.info("抓取调度器启动：周期 {}ms", properties.getScrape().getInterval().toMillis());
        }
    }

    @Override
    public void stop() {
        if (running.compareAndSet(true, false)) {
            ScheduledExecutorService service = this.scheduler;
            this.scheduler = null;
            if (service != null) {
                service.shutdownNow();
                awaitTermination(service);
            }
            log.info("抓取调度器停止");
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // 高 phase：停机序列中最先停调度（任务19 扩展完整 SmartLifecycle 停机序列）
        return Integer.MAX_VALUE;
    }

    private void deliver(MetricProducer producer, ScrapeOutcome outcome) {
        List<ParsedSample> samples = outcome.result().samples();
        if (producer == null) {
            if (registry != null) {
                registry.counter("veritas_mq_samples_dropped_total").increment(samples.size());
            }
            log.debug("MQ 生产者缺席，本轮 {} 条样本计数丢弃（无 MQ 环境降级）", samples.size());
            return;
        }
        for (ParsedSample sample : samples) {
            producer.send(sample);
        }
    }

    private Timer roundTimer() {
        if (registry == null) {
            return null;
        }
        return Timer.builder("veritas_scrape_round_duration_seconds")
                .description("单轮采集耗时")
                .register(registry);
    }

    @SuppressWarnings("PreferJavaTimeOverload")
    private void countRounds(List<?> mine) {
        if (registry != null) {
            registry.counter("veritas_scrape_rounds_total").increment();
        }
        log.debug("抓取轮完成：本实例目标 {} 个", mine.size());
    }

    private static void awaitTermination(ScheduledExecutorService scheduler) {
        try {
            scheduler.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static ScheduledExecutorService newScheduler() {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "veritas-scrape-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }
}
