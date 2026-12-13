package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import com.veritas.common.BizException;
import com.veritas.common.LabelsHash;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.store.redis.RealtimeWriter;

import java.io.IOException;
import java.util.Map;
import java.util.OptionalDouble;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * MetricQueryService 单元测试（spec metric-query 口径路由 + 降级链）：
 * sum/avg/max/count 走 ES 聚合（请求组装：索引/term/range/label 过滤/app 保留键）；
 * realtime 直读不触 ES；ES 失败降级实时层（degraded=true）；两层皆不可用 50001；
 * 参数非法 40001；指标不存在 value=null 正常空返回。
 */
class MetricQueryServiceTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;
    private static final String METRIC = "llm_tokens_total";

    @SuppressWarnings("unchecked")
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final RealtimeWriter realtime = mock(RealtimeWriter.class);
    private MetricQueryService service;

    @BeforeEach
    void setUp() {
        service = new MetricQueryService(client, realtime, new VeritasProperties(),
                QueryCache.disabled(), new SentinelGuard());
    }

    private static SearchResponse<Object> response(Agg agg, Double value, long total) {
        SearchResponse.Builder<Object> b = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(total).relation(TotalHitsRelation.Eq))
                        .hits(java.util.List.of()));
        switch (agg) {
            case SUM -> {
                if (value != null) {
                    b.aggregations("v", Aggregate.of(x -> x.sum(s -> s.value(value))));
                }
            }
            case AVG -> {
                if (value != null) {
                    b.aggregations("v", Aggregate.of(x -> x.avg(s -> s.value(value))));
                }
            }
            case MAX -> {
                if (value != null) {
                    b.aggregations("v", Aggregate.of(x -> x.max(s -> s.value(value))));
                }
            }
            case COUNT -> {
                // count 取 hits total，无聚合体
            }
        }
        return b.build();
    }

    private MetricQueryRequest request(Agg agg, Map<String, String> labels, String app,
                                       boolean realtimeFlag) {
        return new MetricQueryRequest(METRIC, FROM, TO, agg, labels, app, realtimeFlag);
    }

    private void stubSearch(Agg agg, Double value, long total) throws IOException {
        doReturn(response(agg, value, total)).when(client)
                .search(any(SearchRequest.class), any());
    }

    @Test
    @DisplayName("sum 走 ES 聚合并返回聚合值（degraded=false）")
    void sumAggregates() throws Exception {
        stubSearch(Agg.SUM, 42.0, 3);
        MetricQueryResult result = service.aggregate(
                request(Agg.SUM, Map.of("provider", "openai"), null, false));
        assertThat(result.value()).isEqualTo(42.0);
        assertThat(result.degraded()).isFalse();
        assertThat(result.metric()).isEqualTo(METRIC);
        assertThat(result.agg()).isEqualTo("SUM");
    }

    @Test
    @DisplayName("avg/max/count 各自取对应口径（count 取命中文档数）")
    void avgMaxCountAggregates() throws Exception {
        stubSearch(Agg.AVG, 2.5, 4);
        assertThat(service.aggregate(request(Agg.AVG, Map.of(), null, false)).value())
                .isEqualTo(2.5);
        stubSearch(Agg.MAX, 9.0, 4);
        assertThat(service.aggregate(request(Agg.MAX, Map.of(), null, false)).value())
                .isEqualTo(9.0);
        stubSearch(Agg.COUNT, null, 7);
        assertThat(service.aggregate(request(Agg.COUNT, Map.of(), null, false)).value())
                .isEqualTo(7.0);
    }

    @Test
    @DisplayName("ES 请求组装：mon-metric-* + metric/app/label term + ts range")
    void searchRequestBuilt() throws IOException {
        stubSearch(Agg.SUM, 1.0, 1);
        service.aggregate(request(Agg.SUM,
                Map.of("provider", "openai", "kind", "prompt"), "demo", false));
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(client).search(captor.capture(), any());
        SearchRequest req = captor.getValue();
        assertThat(req.index()).containsExactly("mon-metric-*");
        assertThat(req.size()).isEqualTo(0);
        var filters = req.query().bool().filter();
        assertThat(filters).hasSize(5); // metric + ts range + provider + kind + app
        assertThat(filters.stream()
                .filter(f -> f.isTerm() && "metric".equals(f.term().field()))
                .map(f -> f.term().value().stringValue()))
                .containsExactly(METRIC);
        assertThat(filters.stream()
                .filter(f -> f.isTerm() && "labels.provider".equals(f.term().field()))
                .map(f -> f.term().value().stringValue()))
                .containsExactly("openai");
        assertThat(filters.stream()
                .filter(f -> f.isTerm() && "labels.kind".equals(f.term().field()))
                .map(f -> f.term().value().stringValue()))
                .containsExactly("prompt");
        assertThat(filters.stream()
                .filter(f -> f.isTerm() && "app".equals(f.term().field()))
                .map(f -> f.term().value().stringValue()))
                .containsExactly("demo");
        assertThat(filters.stream().anyMatch(f -> f.isRange())).isTrue();
    }

    @Test
    @DisplayName("指标不存在：聚合无值返回 null（正常空返回，code=0 语义）")
    void unknownMetricNullValue() throws Exception {
        stubSearch(Agg.SUM, null, 0);
        MetricQueryResult result = service.aggregate(request(Agg.SUM, Map.of(), null, false));
        assertThat(result.value()).isNull();
        assertThat(result.degraded()).isFalse();
    }

    @Test
    @DisplayName("realtime=true 直读实时层，不触 ES")
    void realtimeReadSkipsEs() throws Exception {
        when(realtime.read(eq("demo"), eq(METRIC),
                eq(LabelsHash.of(Map.of("tool", "chat")))))
                .thenReturn(OptionalDouble.of(9.9));
        MetricQueryResult result = service.aggregate(
                request(Agg.SUM, Map.of("tool", "chat", "app", "demo"), "demo", true));
        assertThat(result.value()).isEqualTo(9.9);
        assertThat(result.degraded()).isFalse();
        verify(client, never()).search(any(SearchRequest.class), any());
    }

    @Test
    @DisplayName("realtime 缺 key：value=null 正常空返回")
    void realtimeMissingNull() {
        when(realtime.read(anyString(), anyString(), anyString()))
                .thenReturn(OptionalDouble.empty());
        MetricQueryResult result = service.aggregate(
                request(Agg.SUM, Map.of("tool", "chat", "app", "demo"), "demo", true));
        assertThat(result.value()).isNull();
        assertThat(result.degraded()).isFalse();
    }

    @Test
    @DisplayName("realtime 未指明 app：40001（无法定位实时层 key）")
    void realtimeWithoutAppRejected() {
        assertThatThrownBy(() -> service.aggregate(
                request(Agg.SUM, Map.of("tool", "chat"), null, true)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("app")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("realtime label 键不在白名单：40001（高基数键禁止入查询面）")
    void realtimeLabelKeyOutsideWhitelistRejected() {
        assertThatThrownBy(() -> service.aggregate(
                request(Agg.SUM, Map.of("uid", "1", "app", "demo"), "demo", true)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("ES 不可用降级实时层：可读则返回实时值 + degraded=true")
    void esFailureDegradesToRealtime() throws IOException {
        doThrow(new IOException("es down")).when(client)
                .search(any(SearchRequest.class), any());
        when(realtime.read(eq("demo"), eq(METRIC),
                eq(LabelsHash.of(Map.of("tool", "chat")))))
                .thenReturn(OptionalDouble.of(5.5));
        MetricQueryResult result = service.aggregate(
                request(Agg.SUM, Map.of("tool", "chat", "app", "demo"), "demo", false));
        assertThat(result.value()).isEqualTo(5.5);
        assertThat(result.degraded()).isTrue();
    }

    @Test
    @DisplayName("ES 与实时层均不可用：50001 存储不可用")
    void bothLayersUnavailableThrowsStore() throws IOException {
        doThrow(new IOException("es down")).when(client)
                .search(any(SearchRequest.class), any());
        when(realtime.read(anyString(), anyString(), anyString()))
                .thenReturn(OptionalDouble.empty());
        assertThatThrownBy(() -> service.aggregate(
                request(Agg.SUM, Map.of("tool", "chat", "app", "demo"), "demo", false)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(50001);
    }

    @Test
    @DisplayName("ES 不可用且查询缺 series 标识（无 app）：50001")
    void esFailureWithoutSeriesIdentityThrowsStore() throws IOException {
        doThrow(new IOException("es down")).when(client)
                .search(any(SearchRequest.class), any());
        assertThatThrownBy(() -> service.aggregate(request(Agg.SUM, Map.of(), null, false)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(50001);
    }

    @Test
    @DisplayName("from >= to 时间窗非法：40001")
    void fromNotBeforeToRejected() {
        assertThatThrownBy(() -> new MetricQueryRequest(METRIC, TO, FROM, Agg.SUM,
                Map.of(), null, false))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> new MetricQueryRequest(METRIC, FROM, FROM, Agg.SUM,
                Map.of(), null, false))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("metric 空白：40001")
    void blankMetricRejected() {
        assertThatThrownBy(() -> new MetricQueryRequest(" ", FROM, TO, Agg.SUM,
                Map.of(), null, false))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }
}
