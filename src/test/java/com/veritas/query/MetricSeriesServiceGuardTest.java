package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.DateHistogramBucket;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.veritas.common.BizException;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务 17 序列防护链红→绿：缓存命中（含 interval 分 key）与熔断打开 50001
 * （序列无实时层降级路径——直返存储不可用）。
 */
class MetricSeriesServiceGuardTest {

    private static final String METRIC = "gateway_requests_total";
    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 300_000L;

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final VeritasProperties properties = new VeritasProperties();
    private MetricSeriesService service;
    private QueryCache cache;

    @BeforeEach
    void setUp() {
        cache = new QueryCache(10, Duration.ofSeconds(30));
        service = new MetricSeriesService(client, properties, cache, new SentinelGuard());
    }

    @BeforeEach
    @AfterEach
    void cleanDegradeRules() {
        DegradeRuleManager.loadRules(List.of());
    }

    @Test
    @DisplayName("缓存命中：同参二连发 ES 计数 1 次，序列点一致")
    void cacheHitsForRepeatedSeries() throws Exception {
        stubHistogram(FROM + 60_000L, 5.0);
        MetricSeriesRequest request = series(Interval.MIN_1);

        MetricSeriesResult first = service.series(request);
        MetricSeriesResult second = service.series(request);

        assertThat(first.points()).hasSize(1);
        assertThat(first.points().get(0).value()).isEqualTo(5.0);
        assertThat(second.points()).hasSize(1);
        verify(client, times(1)).search(any(SearchRequest.class), any());
        assertThat(cache.hitCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("不同 interval 分 key：1m 与 5m 二连发 ES 计数 2 次")
    void differentIntervalDistinctKeys() throws Exception {
        stubHistogram(FROM + 60_000L, 5.0);
        service.series(series(Interval.MIN_1));
        service.series(series(Interval.MIN_5));

        verify(client, times(2)).search(any(SearchRequest.class), any());
    }

    @Test
    @DisplayName("熔断打开：异常比例触发后第三次不碰 ES，直返 50001（序列无实时层）")
    void circuitOpenReturnsStoreUnavailable() throws Exception {
        DegradeRule rule = new DegradeRule(SentinelGuard.ES_RESOURCE)
                .setGrade(CircuitBreakerStrategy.ERROR_RATIO.ordinal())
                .setCount(0.5)
                .setMinRequestAmount(2)
                .setStatIntervalMs(10_000)
                .setTimeWindow(10);
        DegradeRuleManager.loadRules(List.of(rule));
        doThrow(new IOException("es-down")).when(client)
                .search(any(SearchRequest.class), any());

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> service.series(series(Interval.MIN_1)))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getCode())
                    .isEqualTo(50001);
        }
        // 熔断打开：第三次仍未触 ES（计数 2）且快速失败 50001
        long start = System.nanoTime();
        assertThatThrownBy(() -> service.series(series(Interval.MIN_1)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(50001);
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1000);
        verify(client, times(2)).search(any(SearchRequest.class), any());
    }

    // ---------- helpers ----------

    private static MetricSeriesRequest series(Interval interval) {
        return new MetricSeriesRequest(METRIC, FROM, TO, interval, Map.of(), null, null);
    }

    private void stubHistogram(long bucketTs, double value) throws IOException {
        Aggregate histogram = Aggregate.of(x -> x.dateHistogram(
                d -> d.buckets(b -> b.array(List.of(DateHistogramBucket.of(bb -> bb
                        .key(bucketTs).docCount(1)
                        .aggregations("v", Aggregate.of(s -> s.sum(v -> v.value(value))))))))));
        SearchResponse<Object> response = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(1).relation(TotalHitsRelation.Eq)).hits(List.of()))
                .aggregations("histogram", histogram)
                .build();
        doReturn(response).when(client).search(any(SearchRequest.class), any());
    }
}
