package com.veritas.query;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 事件明细检索服务（spec event-detail-search 主流程）：
 * 按事件域路由 {@code mon-{domain}-*} 只读检索——时间窗 range + trace_id 精确
 * term + 低基数维度 term 过滤，按时间倒序分页（trackTotalHits 精确 total）。
 *
 * <p>索引不存在/暂无数据 → 空列表 + total=0 正常返回（ignoreUnavailable，
 * 不以 404 异常打断查询面）；ES 不可用 → 50001。本能力只读，不改变任何事件
 * 写入方语义（含网关审计哈希链合规留痕）。
 */
public class EventSearchService {

    private static final Logger LOG = LoggerFactory.getLogger(EventSearchService.class);

    /**
     * 时间戳字段（事件明细写入约定，按日滚动文档）。
     */
    static final String TS_FIELD = "ts";
    /**
     * 精确反查字段（三向关联跳转入口）。
     */
    static final String TRACE_ID_FIELD = "trace_id";

    private final ElasticsearchClient client;

    public EventSearchService(ElasticsearchClient client) {
        this.client = client;
    }

    /**
     * 执行事件检索（请求经校验；存储故障抛 BizException 50001）。
     */
    public EventSearchResult search(EventSearchRequest request) {
        try {
            return toResult(client.search(buildRequest(request), Object.class));
        } catch (IOException e) {
            LOG.warn("[event-search] ES 检索失败: domain={} trace_id={}",
                    request.domain(), request.traceId(), e);
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（事件检索 ES 失败）", e);
        }
    }

    /**
     * 组装 ES 检索请求：bool filter（ts range + trace_id term + dims 顶层
     * 字段 term），ts 倒序，from/size 分页，trackTotalHits 精确计数，
     * ignoreUnavailable 容忍索引未建立（spec：暂无数据正常空返回）。
     */
    private static SearchRequest buildRequest(EventSearchRequest request) {
        return new SearchRequest.Builder()
                .index(request.domain().indexPattern())
                .ignoreUnavailable(true)
                .from((request.page() - 1) * request.size())
                .size(request.size())
                .trackTotalHits(t -> t.enabled(true))
                .sort(s -> s.field(f -> f.field(TS_FIELD).order(SortOrder.Desc)))
                .query(q -> q.bool(bool -> {
                    bool.filter(f -> f.range(r -> r.field(TS_FIELD)
                            .gte(JsonData.of(request.from()))
                            .lte(JsonData.of(request.to()))));
                    if (request.traceId() != null) {
                        bool.filter(f -> f.term(t -> t.field(TRACE_ID_FIELD)
                                .value(request.traceId())));
                    }
                    request.dims().forEach((k, v) ->
                            bool.filter(f -> f.term(t -> t.field(k).value(v))));
                    return bool;
                }))
                .build();
    }

    /**
     * 响应转结果：hits {@code _source} 原样透传 items（事件字段因域而异，
     * 新增事件域不改查询契约）+ total 精确值。
     */
    @SuppressWarnings("unchecked")
    private static EventSearchResult toResult(SearchResponse<Object> resp) {
        long total = resp.hits().total() == null ? 0L : resp.hits().total().value();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Hit<Object> hit : resp.hits().hits()) {
            Object source = hit.source();
            if (source instanceof Map<?, ?> src) {
                items.add((Map<String, Object>) src);
            }
        }
        return new EventSearchResult(total, List.copyOf(items));
    }
}
