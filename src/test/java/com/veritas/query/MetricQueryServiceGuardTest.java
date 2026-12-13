package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.store.redis.RealtimeWriter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务 17 查询防护链红→绿：缓存命中（同参二连发 ES 计数 1）/ realtime 旁路 /
 * degraded 不入缓存 / 熔断打开不碰 ES 直落实时层（mock ES 异常 → 异常比例触发）。
 */
class MetricQueryServiceGuardTest {

    private static final String METRIC = "gateway_requests_total";
    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 60_000L;

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final RealtimeWriter realtime = mock(RealtimeWriter.class);
    private final VeritasProperties properties = new VeritasProperties();
    private MetricQueryService service;
    private QueryCache cache;

    @BeforeEach
    void setUp() {
        cache = new QueryCache(10, Duration.ofSeconds(30));
        service = new MetricQueryService(client, realtime, properties, cache,
                new SentinelGuard());
    }

    @BeforeEach
    @AfterEach
    void cleanDegradeRules() {
        DegradeRuleManager.loadRules(List.of());
    }

    // ---------- 缓存 ----------

    @Test
    @DisplayName("缓存命中：同参二连发 ES 调用计数 1 次，两次结果一致")
    void cacheHitsForRepeatedQuery() throws Exception {
        stubSum(5.0, 3);
        MetricQueryRequest request = request(Agg.SUM, Map.of(), null, false);

        MetricQueryResult first = service.aggregate(request);
        MetricQueryResult second = service.aggregate(request);

        assertThat(first.value()).isEqualTo(5.0);
        assertThat(first.degraded()).isFalse();
        assertThat(second.value()).isEqualTo(5.0);
        assertThat(second.degraded()).isFalse();
        verify(client, times(1)).search(any(SearchRequest.class), any());
        assertThat(cache.hitCount()).isEqualTo(1);
        assertThat(cache.missCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("realtime 查询旁路缓存：二连发走实时层两次，ES 零调用")
    void realtimeBypassesCache() throws Exception {
        when(realtime.read("app1", METRIC, com.veritas.common.LabelsHash.of(Map.of())))
                .thenReturn(OptionalDouble.of(1.23));
        MetricQueryRequest request = request(Agg.SUM, Map.of("app", "app1"), "app1", true);

        MetricQueryResult first = service.aggregate(request);
        MetricQueryResult second = service.aggregate(request);

        assertThat(first.value()).isEqualTo(1.23);
        assertThat(second.value()).isEqualTo(1.23);
        assertThat(first.degraded()).isFalse();
        verify(realtime, times(2)).read("app1", METRIC, com.veritas.common.LabelsHash.of(Map.of()));
        verify(client, times(0)).search(any(SearchRequest.class), any());
        assertThat(cache.hitCount()).isZero();
    }

    @Test
    @DisplayName("降级结果不入缓存：ES 持续失败二连发，每次都真调 ES 并降级")
    void degradedResultNotCached() throws Exception {
        doThrow(new IOException("es-down")).when(client)
                .search(any(SearchRequest.class), any());
        when(realtime.read("app1", METRIC, com.veritas.common.LabelsHash.of(Map.of())))
                .thenReturn(OptionalDouble.of(1.23));
        MetricQueryRequest request = request(Agg.SUM, Map.of("app", "app1"), "app1", false);

        MetricQueryResult first = service.aggregate(request);
        MetricQueryResult second = service.aggregate(request);

        assertThat(first.degraded()).isTrue();
        assertThat(first.value()).isEqualTo(1.23);
        assertThat(second.degraded()).isTrue();
        verify(client, times(2)).search(any(SearchRequest.class), any());
        assertThat(cache.hitCount()).isZero();
    }

    @Test
    @DisplayName("不同聚合口径分 key：sum 与 count 二连发 ES 计数 2 次")
    void differentAggUsesDifferentKeys() throws Exception {
        stubSum(5.0, 3);
        stubCount(3);
        service.aggregate(request(Agg.SUM, Map.of(), null, false));
        service.aggregate(request(Agg.COUNT, Map.of(), null, false));

        verify(client, times(2)).search(any(SearchRequest.class), any());
    }

    // ---------- 熔断 ----------

    @Test
    @DisplayName("熔断打开：异常比例触发后第三次不再调 ES，直落实时层 degraded=true")
    void circuitOpenSkipsEsAndDegrades() throws Exception {
        DegradeRule rule = new DegradeRule(SentinelGuard.ES_RESOURCE)
                .setGrade(CircuitBreakerStrategy.ERROR_RATIO.ordinal())
                .setCount(0.5)
                .setMinRequestAmount(2)
                .setStatIntervalMs(10_000)
                .setTimeWindow(10);
        DegradeRuleManager.loadRules(List.of(rule));
        doThrow(new IOException("es-down")).when(client)
                .search(any(SearchRequest.class), any());
        when(realtime.read("app1", METRIC, com.veritas.common.LabelsHash.of(Map.of())))
                .thenReturn(OptionalDouble.of(1.23));
        MetricQueryRequest request = request(Agg.SUM, Map.of("app", "app1"), "app1", false);

        MetricQueryResult first = service.aggregate(request);
        MetricQueryResult second = service.aggregate(request);
        MetricQueryResult third = service.aggregate(request);

        assertThat(first.degraded()).isTrue();
        assertThat(second.degraded()).isTrue();
        assertThat(third.degraded()).isTrue();
        assertThat(third.value()).isEqualTo(1.23);
        // 熔断打开：第三次未触 ES（仍 2 次），实时层兜底 3 次
        verify(client, times(2)).search(any(SearchRequest.class), any());
        verify(realtime, times(3))
                .read("app1", METRIC, com.veritas.common.LabelsHash.of(Map.of()));
    }

    // ---------- helpers ----------

    private MetricQueryRequest request(Agg agg, Map<String, String> labels, String app,
                                       boolean realtimeFlag) {
        return new MetricQueryRequest(METRIC, FROM, TO, agg, labels, app, realtimeFlag);
    }

    private void stubSum(Double value, long total) throws IOException {
        SearchResponse.Builder<Object> b = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(total).relation(TotalHitsRelation.Eq))
                        .hits(List.of()));
        if (value != null) {
            b.aggregations("v", Aggregate.of(x -> x.sum(s -> s.value(value))));
        }
        doReturn(b.build()).when(client).search(any(SearchRequest.class), any());
    }

    private void stubCount(long total) throws IOException {
        SearchResponse.Builder<Object> b = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(total).relation(TotalHitsRelation.Eq))
                        .hits(List.of()));
        doReturn(b.build()).when(client).search(any(SearchRequest.class), any());
    }
}
