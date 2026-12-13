package com.veritas.observe;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 存储容量水位自举指标（任务 18）：索引文档量 / 索引字节 / 磁盘使用率
 * （design：索引大小/文档量/磁盘水位供大盘自检页，读失败保留旧值或 NaN=未知，
 * 不阻断——spec「存储水位信息读取失败：自检页显示未知，不报错」）。
 *
 * <p>周期采样（默认 60s，daemon 线程）缓存快照，gauge 读缓存——
 * 抓取路径零 ES 触达。
 */
public final class EsCapacityMetrics implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EsCapacityMetrics.class);

    /**
     * 一次采样快照（三水位）。
     */
    public record Snapshot(long indexDocs, long indexBytes, double diskUsedPercent) {
    }

    /**
     * 快照读取器（允许抛受检异常——ES client IO 失败由采样层兜底）。
     */
    @FunctionalInterface
    public interface SnapshotReader {

        Snapshot read() throws Exception;
    }

    public static final String INDEX_DOCS = "veritas_es_index_docs";
    public static final String INDEX_BYTES = "veritas_es_index_bytes";
    public static final String DISK_USED_PERCENT = "veritas_es_disk_used_percent";

    private final SnapshotReader reader;
    private final ScheduledExecutorService scheduler;
    private volatile Snapshot current;

    public EsCapacityMetrics(
            MeterRegistry registry, SnapshotReader reader, Duration interval) {
        this.reader = reader;
        Gauge.builder(INDEX_DOCS, this, m -> m.docsValue())
                .description("监控索引文档量水位")
                .register(registry);
        Gauge.builder(INDEX_BYTES, this, m -> m.bytesValue())
                .description("监控索引字节水位")
                .register(registry);
        Gauge.builder(DISK_USED_PERCENT, this, m -> m.diskValue())
                .description("ES 磁盘使用率水位（%）")
                .register(registry);
        sampleOnce();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "es-capacity-sampler");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleAtFixedRate(
                this::sampleOnce, interval.toMillis(), interval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    /**
     * 触发一次采样（构造首采与周期调度共用；失败保留旧值）。
     */
    void sampleOnce() {
        try {
            current = reader.read();
        } catch (Exception e) {
            log.warn("[capacity] ES 容量水位采样失败，保留上一次快照: {}", e.getMessage());
        }
    }

    private double docsValue() {
        Snapshot snapshot = current;
        return snapshot == null ? Double.NaN : snapshot.indexDocs();
    }

    private double bytesValue() {
        Snapshot snapshot = current;
        return snapshot == null ? Double.NaN : snapshot.indexBytes();
    }

    private double diskValue() {
        Snapshot snapshot = current;
        return snapshot == null ? Double.NaN : snapshot.diskUsedPercent();
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
