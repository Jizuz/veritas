package com.veritas.observe;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.query.QueryCache;
import com.veritas.query.QueryCacheKey;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 查询防护链自举指标（任务 18 红阶段）：
 * 拒绝计数按 reason 分标签、缓存命中/未命中暴露为 FunctionCounter。
 */
class QueryMetricsTest {

    private static QueryCacheKey key(String metric) {
        return QueryCacheKey.forQuery(metric, 0L, 1000L, "SUM", Map.of());
    }

    @Test
    @DisplayName("缓存命中/未命中暴露为 FunctionCounter 并随计数推进")
    void cacheHitsAndMissesExposedAsFunctionCounters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        QueryCache cache = new QueryCache(10, Duration.ofSeconds(30));
        QueryMetrics metrics = new QueryMetrics(registry);

        metrics.bindCache(cache);
        cache.put(key("m1"), "v1");
        cache.getIfPresent(key("m1"));
        cache.getIfPresent(key("m2"));

        FunctionCounter hits = registry.get(QueryMetrics.CACHE_HITS).functionCounter();
        FunctionCounter misses = registry.get(QueryMetrics.CACHE_MISSES).functionCounter();
        assertThat(hits.count()).isEqualTo(1.0);
        assertThat(misses.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("拒绝计数按 reason 标签区分限流与熔断")
    void rejectedCountedSeparatelyByReason() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        QueryMetrics metrics = new QueryMetrics(registry);

        metrics.rateLimited();
        metrics.rateLimited();
        metrics.circuitOpen();

        assertThat(registry.get(QueryMetrics.REJECTED)
                .tag("reason", QueryMetrics.REASON_RATE_LIMIT).counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get(QueryMetrics.REJECTED)
                .tag("reason", QueryMetrics.REASON_CIRCUIT_OPEN).counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("NOOP 形态全部空转不注册指标")
    void noopRegistersNothingAndIsSilent() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        QueryCache cache = new QueryCache(10, Duration.ofSeconds(30));

        QueryMetrics.NOOP.bindCache(cache);
        QueryMetrics.NOOP.rateLimited();
        QueryMetrics.NOOP.circuitOpen();

        assertThat(registry.getMeters()).isEmpty();
        assertThat(QueryMetrics.NOOP).isSameAs(QueryMetrics.NOOP);
    }
}
