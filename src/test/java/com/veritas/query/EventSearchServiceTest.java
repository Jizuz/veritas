package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * EventSearchService 单元测试（spec event-detail-search 主流程 + 异常场景）：
 * 请求组装（索引路由/trace_id term/dims term/range/ts 倒序分页/trackTotalHits）；
 * _source 透传 + total；空命中零返回；索引缺失走 ignoreUnavailable 空返回；
 * ES 不可用 50001；record 校验（窗口/page/size/深分页）40001。
 */
class EventSearchServiceTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;

    @SuppressWarnings("unchecked")
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private EventSearchService service;

    @BeforeEach
    void setUp() {
        service = new EventSearchService(client);
    }

    private static EventSearchRequest request(String traceId, Map<String, String> dims,
                                              int page, int size) {
        return new EventSearchRequest(EventDomain.TOOL, FROM, TO, traceId,
                dims == null ? Map.of() : dims, page, size);
    }

    private static SearchResponse<Object> response(long total,
            List<Map<String, Object>> sources) {
        List<Hit<Object>> hits = new ArrayList<>();
        for (Map<String, Object> src : sources) {
            hits.add(Hit.of(h -> h.index("mon-tool-20260101").id("e" + hits.size()).source(src)));
        }
        return new SearchResponse.Builder<Object>()
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(total).relation(TotalHitsRelation.Eq)).hits(hits))
                .build();
    }

    @Test
    @DisplayName("请求组装：域路由 mon-tool-* + trace_id/dims term + range + ts 倒序 + 分页")
    void requestAssembly() throws IOException {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, List.of()));
        service.search(request("t-42", Map.of("tool", "web_search"), 2, 20));
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        org.mockito.Mockito.verify(client).search(captor.capture(), any());
        SearchRequest req = captor.getValue();
        assertThat(req.index()).containsExactly("mon-tool-*");
        assertThat(req.from()).isEqualTo(20);
        assertThat(req.size()).isEqualTo(20);
        assertThat(req.sort()).hasSize(1);
        assertThat(req.sort().get(0).field().field()).isEqualTo("ts");
        assertThat(req.sort().get(0).field().order()).isEqualTo(SortOrder.Desc);
        assertThat(req.ignoreUnavailable()).isTrue();
        assertThat(req.trackTotalHits()).isNotNull();

        List<Query> filters = req.query().bool().filter();
        assertThat(filters).anyMatch(f -> f.isRange()
                && "ts".equals(f.range().field()));
        assertThat(filters).anyMatch(f -> f.isTerm() && "trace_id".equals(f.term().field())
                && "t-42".equals(f.term().value().stringValue()));
        assertThat(filters).anyMatch(f -> f.isTerm() && "tool".equals(f.term().field())
                && "web_search".equals(f.term().value().stringValue()));
    }

    @Test
    @DisplayName("trace_id 未指明：无 trace_id term（dims 仍过滤）")
    void noTraceIdFilter() throws IOException {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, List.of()));
        service.search(request(null, Map.of("result", "error"), 1, 20));
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        org.mockito.Mockito.verify(client).search(captor.capture(), any());
        List<Query> filters = captor.getValue().query().bool().filter();
        assertThat(filters).noneMatch(f -> f.isTerm() && "trace_id".equals(f.term().field()));
        assertThat(filters).anyMatch(f -> f.isTerm() && "result".equals(f.term().field()));
    }

    @Test
    @DisplayName("命中返回：_source 透传 items + total")
    void hitSourcesPassedThrough() throws IOException {
        Map<String, Object> event = Map.of("ts", FROM + 1_000, "trace_id", "t-1",
                "tool", "web_search", "duration_ms", 42.0);
        when(client.search(any(SearchRequest.class), any()))
                .thenReturn(response(25, List.of(event)));
        EventSearchResult result = service.search(request("t-1", null, 1, 20));
        assertThat(result.total()).isEqualTo(25);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0)).containsAllEntriesOf(event);
    }

    @Test
    @DisplayName("索引不存在/无数据：total=0 + items 空正常返回")
    void emptyResult() throws IOException {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, List.of()));
        EventSearchResult result = service.search(request(null, null, 1, 20));
        assertThat(result.total()).isZero();
        assertThat(result.items()).isEmpty();
    }

    @Test
    @DisplayName("ES 不可用：50001 存储不可用")
    void esUnavailableThrowsStore() throws IOException {
        when(client.search(any(SearchRequest.class), any()))
                .thenThrow(new IOException("es down"));
        assertThatThrownBy(() -> service.search(request(null, null, 1, 20)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("存储不可用")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(50001);
    }

    @Test
    @DisplayName("from >= to：40001")
    void fromNotBeforeToRejected() {
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, TO, FROM,
                null, Map.of(), 1, 20))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("时间窗超 30 天：40001")
    void windowOverLimitRejected() {
        long over = EventSearchRequest.MAX_WINDOW_MS + 1;
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, FROM,
                FROM + over, null, Map.of(), 1, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("30")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("size 超上限 100：40001")
    void sizeOverLimitRejected() {
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, FROM, TO,
                null, Map.of(), 1, 101))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("size")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("深分页超限（offset+size > 10000）：40001 且提示收窄")
    void deepPaginationRejected() {
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, FROM, TO,
                null, Map.of(), 10001, 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("深分页")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("page < 1：40001")
    void pageBelowOneRejected() {
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, FROM, TO,
                null, Map.of(), 0, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("page")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }

    @Test
    @DisplayName("trace_id 空白：40001")
    void blankTraceIdRejected() {
        assertThatThrownBy(() -> new EventSearchRequest(EventDomain.TOOL, FROM, TO,
                " ", Map.of(), 1, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("trace_id")
                .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
    }
}
