package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.ArrayPercentilesItem;
import co.elastic.clients.elasticsearch._types.aggregations.DateHistogramBucket;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 序列查询服务单测（spec metric-query 口径路由）：
 * 请求组装（date_histogram/percentiles/过滤）+ 桶解析 + 空/异常分支。
 */
class MetricSeriesServiceTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 300_000L;

    private ElasticsearchClient client;
    private MetricSeriesService service;

    @BeforeEach
    void setUp() {
        client = mock(ElasticsearchClient.class);
        service = new MetricSeriesService(client, new VeritasProperties(),
                QueryCache.disabled(), new SentinelGuard());
    }

    @Test
    @DisplayName("指标口径请求组装：mon-metric-* + date_histogram(ts,1m) + 桶 sum + 全过滤")
    void metricPathRequestAssembly() throws Exception {
        stubSearch(dateHistogramBucket(FROM, sumValue(10.0)));
        MetricSeriesRequest request = new MetricSeriesRequest("llm_tokens_total",
                FROM, TO, Interval.MIN_1, Map.of("provider", "openai"), "demo", null);
        service.series(request);
        SearchRequest sent = captureRequest();
        String json = sent.toString();
        assertThat(json).contains("mon-metric-*");
        assertThat(json).contains("\"date_histogram\"");
        assertThat(json).contains("\"field\":\"ts\"");
        assertThat(json).contains("\"fixed_interval\":\"1m\"");
        assertThat(json).contains("\"sum\"");
        assertThat(json).contains("\"field\":\"value\"");
        assertThat(json).contains("\"term\":{\"metric\":{\"value\":\"llm_tokens_total\"}}");
        assertThat(json).contains("\"term\":{\"app\":{\"value\":\"demo\"}}");
        assertThat(json).contains("\"term\":{\"labels.provider\":{\"value\":\"openai\"}}");
    }

    @Test
    @DisplayName("interval 档位透传：1d → fixed_interval 1d")
    void intervalPassthrough() throws Exception {
        stubSearch();
        service.series(new MetricSeriesRequest("m", FROM, TO, Interval.DAY_1, Map.of(), null, null));
        assertThat(captureRequest().toString()).contains("\"fixed_interval\":\"1d\"");
    }

    @Test
    @DisplayName("分位数口径路由：mapping 命中 → 事件索引 + 耗时字段 percentiles(p99)")
    void percentileRoutingAssembly() throws Exception {
        stubSearch(percentileBucket(FROM, "99.0", 123.5));
        MetricSeriesRequest request = new MetricSeriesRequest(
                "yibot_sse_first_token_seconds", FROM, TO, Interval.MIN_5, Map.of(), null, Percentile.P99);
        MetricSeriesResult result = service.series(request);
        SearchRequest sent = captureRequest();
        String json = sent.toString();
        assertThat(json).contains("mon-llm-*");
        assertThat(json).contains("\"percentiles\"");
        assertThat(json).contains("\"field\":\"first_token_ms\"");
        assertThat(json).contains("\"percents\":[99.0]");
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).value()).isEqualTo(123.5);
    }

    @Test
    @DisplayName("mapping 未命中 → 40001 明示 percentile 口径未配置")
    void percentileMappingMiss() {
        MetricSeriesRequest request = new MetricSeriesRequest(
                "unknown_duration_metric", FROM, TO, Interval.MIN_1, Map.of(), null, Percentile.P50);
        assertThatThrownBy(() -> service.series(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("percentile")
                .hasMessageContaining("unknown_duration_metric")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(ErrorCode.BAD_PARAM.code());
    }

    @Test
    @DisplayName("桶解析：points 按桶起点升序、值对拍")
    void pointsParsedAscending() throws Exception {
        stubSearch(
                dateHistogramBucket(FROM, sumValue(10.0)),
                dateHistogramBucket(FROM + 60_000, sumValue(20.0)));
        MetricSeriesResult result = service.series(
                new MetricSeriesRequest("m", FROM, TO, Interval.MIN_1, Map.of(), null, null));
        assertThat(result.points()).hasSize(2);
        assertThat(result.points().get(0).ts()).isEqualTo(FROM);
        assertThat(result.points().get(0).value()).isEqualTo(10.0);
        assertThat(result.points().get(1).ts()).isEqualTo(FROM + 60_000);
        assertThat(result.points().get(1).value()).isEqualTo(20.0);
        assertThat(result.interval()).isEqualTo("1m");
        assertThat(result.degraded()).isFalse();
    }

    @Test
    @DisplayName("空数据：buckets 空 → points 空列表正常返回（非报错）")
    void emptyBucketsEmptyPoints() throws Exception {
        stubSearch();
        MetricSeriesResult result = service.series(
                new MetricSeriesRequest("m", FROM, TO, Interval.MIN_1, Map.of(), null, null));
        assertThat(result.points()).isEmpty();
    }

    @Test
    @DisplayName("ES 不可用 → 50001（序列无实时层降级路径）")
    void esFailure50001() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenThrow(new IOException("es down"));
        assertThatThrownBy(() -> service.series(
                new MetricSeriesRequest("m", FROM, TO, Interval.MIN_1, Map.of(), null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(ErrorCode.STORE_UNAVAILABLE.code());
    }

    @Test
    @DisplayName("桶聚合体缺失 → 该点 value=null（不误报 0）")
    void bucketWithoutAggValueNull() throws Exception {
        stubSearch(DateHistogramBucket.of(b -> b.key(FROM).docCount(1)));
        MetricSeriesResult result = service.series(
                new MetricSeriesRequest("m", FROM, TO, Interval.MIN_1, Map.of(), null, null));
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).value()).isNull();
    }

    @Test
    @DisplayName("percentiles 响应 array 形态兼容（keyed=false 配置路径）")
    void percentileArrayFormCompat() throws Exception {
        stubSearch(DateHistogramBucket.of(b -> b.key(FROM).docCount(1).aggregations("v",
                Aggregate.of(x -> x.tdigestPercentiles(t -> t.values(v -> v.array(
                        List.of(ArrayPercentilesItem.of(i -> i.key("99.0").value(77.5))))))))));
        MetricSeriesResult result = service.series(new MetricSeriesRequest(
                "yibot_llm_inference_seconds", FROM, TO, Interval.MIN_1, Map.of(), null,
                Percentile.P99));
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).value()).isEqualTo(77.5);
    }

    // ---------- helpers ----------

    private SearchRequest captureRequest() throws Exception {
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        org.mockito.Mockito.verify(client).search(captor.capture(), any());
        return captor.getValue();
    }

    private void stubSearch(DateHistogramBucket... buckets) throws Exception {
        Aggregate histogram = Aggregate.of(x -> x.dateHistogram(
                d -> d.buckets(b -> b.array(List.of(buckets)))));
        SearchResponse<Object> response = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(1).relation(TotalHitsRelation.Eq)).hits(List.of()))
                .aggregations("histogram", histogram)
                .build();
        when(client.search(any(SearchRequest.class), any())).thenReturn(response);
    }

    private static DateHistogramBucket dateHistogramBucket(long ts, Aggregate sumAgg) {
        return DateHistogramBucket.of(b -> b.key(ts).docCount(1).aggregations("v", sumAgg));
    }

    private static Aggregate sumValue(double value) {
        return Aggregate.of(x -> x.sum(s -> s.value(value)));
    }

    /**
     * keyed 形态（ES 8.13 percentiles 默认响应：{"99.0":"123.5"}，值为字符串）。
     */
    private static DateHistogramBucket percentileBucket(long ts, String key, double value) {
        return DateHistogramBucket.of(b -> b.key(ts).docCount(1).aggregations("v",
                Aggregate.of(x -> x.tdigestPercentiles(t -> t.values(v -> v.keyed(
                        Map.of(key, Double.toString(value))))))));
    }
}
