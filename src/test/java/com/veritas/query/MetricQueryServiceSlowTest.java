package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.veritas.common.BizException;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.store.redis.RealtimeWriter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 慢指标聚合分支单元测试（spec slow-metric-aggregation）：
 * 命中注册表走事件索引聚合（avg 口径 + 样本量 + 档位 3）；未命中走既有指标路径（回归）；
 * realtime 拒绝慢指标；非法维度 40001；窗口无数据空返回（value=null, 样本量 0）。
 */
class MetricQueryServiceSlowTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 86_400_000L;

    @SuppressWarnings("unchecked")
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final RealtimeWriter realtime = mock(RealtimeWriter.class);
    private MetricQueryService service;

    @BeforeEach
    void setUp() {
        service = new MetricQueryService(client, realtime, new VeritasProperties(),
                QueryCache.disabled(), new SentinelGuard());
    }

    private static SearchResponse<Object> avgResponse(Double value, long total) {
        return response(Agg.AVG, value, total);
    }

    private static SearchResponse<Object> response(Agg agg, Double value, long total) {
        SearchResponse.Builder<Object> b = new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(total).relation(TotalHitsRelation.Eq))
                        .hits(List.of()));
        if (value != null) {
            switch (agg) {
                case AVG -> b.aggregations("v", Aggregate.of(x -> x.avg(s -> s.value(value))));
                case SUM -> b.aggregations("v", Aggregate.of(x -> x.sum(s -> s.value(value))));
                case MAX -> b.aggregations("v", Aggregate.of(x -> x.max(s -> s.value(value))));
                case COUNT -> {
                    // count 走 hits.total，无聚合体
                }
            }
        }
        return b.build();
    }

    private MetricQueryRequest request(String metric, Agg agg, Map<String, String> labels,
                                       boolean realtimeMode) {
        return new MetricQueryRequest(metric, FROM, TO, agg, labels, null, realtimeMode);
    }

    @Test
    @DisplayName("慢指标走事件索引聚合（avg 口径，样本量与档位随行）")
    void slow_metric_aggregates_over_event_index() throws IOException {
        when(client.search(any(SearchRequest.class), any())).thenReturn(avgResponse(0.82, 40L));

        MetricQueryResult result = service.aggregate(request(
                "evaluator_answer_accuracy", Agg.AVG, Map.of(), false));

        assertThat(result.value()).isEqualTo(0.82);
        assertThat(result.sampleSize()).isEqualTo(40L);
        assertThat(result.tier()).isEqualTo(3);
        assertThat(result.degraded()).isFalse();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(client).search(captor.capture(), any());
        assertThat(captor.getValue().index()).containsExactly("mon-eval-*");
    }

    @Test
    @DisplayName("既有指标仍走 mon-metric-*（回归不变）")
    void regular_metric_keeps_legacy_path() throws IOException {
        when(client.search(any(SearchRequest.class), any()))
                .thenReturn(response(Agg.SUM, 12.0, 3L));

        service.aggregate(request("yibot_tokens_total", Agg.SUM, Map.of(), false));

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(client).search(captor.capture(), any());
        assertThat(captor.getValue().index()).containsExactly("mon-metric-*");
    }

    @Test
    @DisplayName("慢指标拒绝 realtime 直读（40001）")
    void slow_metric_rejects_realtime() throws IOException {
        assertThatThrownBy(() -> service.aggregate(request(
                "feedback_satisfaction_score", Agg.AVG, Map.of(), true)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无实时层");
        verify(client, never()).search(any(SearchRequest.class), any());
    }

    @Test
    @DisplayName("非法维度键拒绝（40001，且不触达 ES）")
    void illegal_dimension_rejected() throws IOException {
        assertThatThrownBy(() -> service.aggregate(request(
                "evaluator_answer_accuracy", Agg.AVG, Map.of("uid", "42"), false)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("uid");
        verify(client, never()).search(any(SearchRequest.class), any());
    }

    @Test
    @DisplayName("窗口内无数据：空值 + 样本量 0（正常返回）")
    void empty_window_returns_null() throws IOException {
        when(client.search(any(SearchRequest.class), any())).thenReturn(avgResponse(null, 0L));

        MetricQueryResult result = service.aggregate(request(
                "evaluator_hallucination_rate", Agg.AVG, Map.of(), false));

        assertThat(result.value()).isNull();
        assertThat(result.sampleSize()).isEqualTo(0L);
        assertThat(result.tier()).isEqualTo(3);
    }
}
