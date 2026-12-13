package com.veritas.observe;

import com.veritas.query.QueryCache;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;

/**
 * 查询防护链自举指标（任务 18）：
 * 拒绝计数 veritas_query_rejected_total{reason=rate-limit|circuit-open} +
 * 缓存命中/未命中 veritas_query_cache_hits_total / misses_total
 * （数据源 = QueryCache 的 AtomicLong 计数，任务 17 预留）。
 */
public final class QueryMetrics {

    public static final String REJECTED = "veritas_query_rejected_total";
    public static final String CACHE_HITS = "veritas_query_cache_hits_total";
    public static final String CACHE_MISSES = "veritas_query_cache_misses_total";

    public static final String REASON_RATE_LIMIT = "rate-limit";
    public static final String REASON_CIRCUIT_OPEN = "circuit-open";

    /**
     * 空转形态（registry 缺席的降级路径/旧构造兼容）。
     */
    public static final QueryMetrics NOOP = new QueryMetrics(null);

    private final MeterRegistry registry;

    public QueryMetrics(MeterRegistry registry) {
        this.registry = registry;
        if (registry != null) {
            // 构造期显式注册（保证 /metrics 端点名称稳定存在，自举冒烟可断言）
            registry.counter(REJECTED, Tags.of(Tag.of("reason", REASON_RATE_LIMIT)));
            registry.counter(REJECTED, Tags.of(Tag.of("reason", REASON_CIRCUIT_OPEN)));
        }
    }

    /**
     * 绑定缓存计数（注册 FunctionCounter，值随 QueryCache 计数推进）。
     */
    public void bindCache(QueryCache cache) {
        if (registry == null || cache == null) {
            return;
        }
        FunctionCounter.builder(CACHE_HITS, cache, QueryCache::hitCount)
                .description("查询缓存命中次数")
                .register(registry);
        FunctionCounter.builder(CACHE_MISSES, cache, QueryCache::missCount)
                .description("查询缓存未命中次数")
                .register(registry);
    }

    /**
     * 限流拒绝计数（42901 出口处调用）。
     */
    public void rateLimited() {
        if (registry != null) {
            registry.counter(REJECTED, "reason", REASON_RATE_LIMIT).increment();
        }
    }

    /**
     * 熔断拒绝计数（CircuitOpen 出口处调用）。
     */
    public void circuitOpen() {
        if (registry != null) {
            registry.counter(REJECTED, "reason", REASON_CIRCUIT_OPEN).increment();
        }
    }
}
