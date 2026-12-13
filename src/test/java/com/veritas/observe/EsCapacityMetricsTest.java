package com.veritas.observe;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 存储容量水位自举指标（任务 18 红阶段）：
 * 采样暴露 gauge；采样失败保留旧值（未知=NaN）；周期线程可关闭。
 */
class EsCapacityMetricsTest {

    @Test
    @DisplayName("采样快照暴露三水位 gauge")
    void sampledSnapshotExposedAsGauges() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EsCapacityMetrics metrics = new EsCapacityMetrics(
                registry, () -> new EsCapacityMetrics.Snapshot(100L, 2048L, 75.5),
                Duration.ofHours(1));

        assertThat(registry.get(EsCapacityMetrics.INDEX_DOCS).gauge().value())
                .isEqualTo(100.0);
        assertThat(registry.get(EsCapacityMetrics.INDEX_BYTES).gauge().value())
                .isEqualTo(2048.0);
        assertThat(registry.get(EsCapacityMetrics.DISK_USED_PERCENT).gauge().value())
                .isEqualTo(75.5);
        metrics.close();
    }

    @Test
    @DisplayName("采样失败保留上一次水位（读取故障不归零）")
    void failedSampleKeepsPreviousValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        EsCapacityMetrics metrics = new EsCapacityMetrics(
                registry,
                () -> {
                    if (calls.incrementAndGet() > 1) {
                        throw failure.updateAndGet(
                                r -> r == null ? new IllegalStateException("es stats down") : r);
                    }
                    return new EsCapacityMetrics.Snapshot(42L, 1024L, 60.0);
                },
                Duration.ofHours(1));

        metrics.sampleOnce();

        assertThat(registry.get(EsCapacityMetrics.INDEX_DOCS).gauge().value())
                .isEqualTo(42.0);
        assertThat(registry.get(EsCapacityMetrics.INDEX_BYTES).gauge().value())
                .isEqualTo(1024.0);
        metrics.close();
    }

    @Test
    @DisplayName("从未采样成功时水位为 NaN（未知语义，spec：不报错给查询方）")
    void neverSampledValuesAreNaN() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EsCapacityMetrics metrics = new EsCapacityMetrics(
                registry,
                () -> {
                    throw new IllegalStateException("es unreachable");
                },
                Duration.ofHours(1));

        assertThat(registry.get(EsCapacityMetrics.INDEX_DOCS).gauge().value()).isNaN();
        assertThat(registry.get(EsCapacityMetrics.INDEX_BYTES).gauge().value()).isNaN();
        assertThat(registry.get(EsCapacityMetrics.DISK_USED_PERCENT).gauge().value()).isNaN();
        metrics.close();
    }
}
