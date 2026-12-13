package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务 17 缓存红→绿：命中/未命中、disabled 直通、命中计数（任务 18 指标数据源）、
 * key 五元组 + interval/percentile 区分。
 */
class QueryCacheTest {

    private static final QueryCacheKey BASE_KEY =
            QueryCacheKey.forQuery("m", 1L, 2L, "SUM", Map.of("app", "a"));

    @Test
    @DisplayName("miss → put → 命中，计数 hit=1/miss=1")
    void putThenGetHits() {
        QueryCache cache = new QueryCache(10, Duration.ofSeconds(30));

        assertThat(cache.<MetricQueryResult>getIfPresent(BASE_KEY)).isNull();

        MetricQueryResult value = new MetricQueryResult("m", "SUM", 1L, 2L, 5.0, false);
        cache.put(BASE_KEY, value);

        assertThat(cache.<MetricQueryResult>getIfPresent(BASE_KEY)).isSameAs(value);
        assertThat(cache.hitCount()).isEqualTo(1);
        assertThat(cache.missCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("disabled：put 空转 get 恒 null 且不计数")
    void disabledIsPassthrough() {
        QueryCache cache = QueryCache.disabled();

        cache.put(BASE_KEY, new MetricQueryResult("m", "SUM", 1L, 2L, 5.0, false));

        assertThat(cache.<MetricQueryResult>getIfPresent(BASE_KEY)).isNull();
        assertThat(cache.hitCount()).isZero();
        assertThat(cache.missCount()).isZero();
    }

    @Test
    @DisplayName("key 区分：五元组任一成分不同即不同 key")
    void keyComponentsDiffer() {
        QueryCacheKey base = QueryCacheKey.forQuery("m", 1L, 2L, "SUM", Map.of("app", "a"));
        assertThat(QueryCacheKey.forQuery("m2", 1L, 2L, "SUM", Map.of("app", "a")))
                .isNotEqualTo(base);
        assertThat(QueryCacheKey.forQuery("m", 3L, 2L, "SUM", Map.of("app", "a")))
                .isNotEqualTo(base);
        assertThat(QueryCacheKey.forQuery("m", 1L, 4L, "SUM", Map.of("app", "a")))
                .isNotEqualTo(base);
        assertThat(QueryCacheKey.forQuery("m", 1L, 2L, "AVG", Map.of("app", "a")))
                .isNotEqualTo(base);
        assertThat(QueryCacheKey.forQuery("m", 1L, 2L, "SUM", Map.of("app", "b")))
                .isNotEqualTo(base);
        // labels 内容相等（序无关）→ 同 key
        assertThat(QueryCacheKey.forQuery("m", 1L, 2L, "SUM", Map.of("app", "a")))
                .isEqualTo(base);
    }

    @Test
    @DisplayName("序列 key：percentile 与 interval 均参与区分")
    void seriesKeyComponentsDiffer() {
        QueryCacheKey series = QueryCacheKey.forSeries(
                "m", 1L, 2L, "SUM", Map.of(), "P99", "1m");
        assertThat(QueryCacheKey.forSeries("m", 1L, 2L, "SUM", Map.of(), "P50", "1m"))
                .isNotEqualTo(series);
        assertThat(QueryCacheKey.forSeries("m", 1L, 2L, "SUM", Map.of(), "P99", "5m"))
                .isNotEqualTo(series);
    }
}
