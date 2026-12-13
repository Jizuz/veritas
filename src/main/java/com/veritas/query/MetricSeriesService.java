package com.veritas.query;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.ArrayPercentilesItem;
import co.elastic.clients.elasticsearch._types.aggregations.DateHistogramAggregate;
import co.elastic.clients.elasticsearch._types.aggregations.DateHistogramBucket;
import co.elastic.clients.elasticsearch._types.aggregations.Percentiles;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import com.veritas.observe.QueryMetrics;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 序列查询服务（spec metric-query + design 口径两条）：
 * ① 指标口径（percentile=null）：ES `mon-metric-*` date_histogram 分桶 + 桶内 sum
 * （counter 增量语义：桶内求和 = 桶内区间增量）；
 * ② 分位数口径（percentile 指定）：percentile-mapping 配置路由事件索引
 * `mon-{domain}-*` → 耗时字段 ES percentiles 聚合（A2 口径，不做直方图桶插值）。
 *
 * <p>索引不存在/无数据 → points 空列表正常空返回；mapping 未命中 → 40001 明示；
 * ES 不可用 → 50001（序列无实时层降级路径——实时层只承载单点最新值）。
 */
public class MetricSeriesService {

    private static final Logger LOG = LoggerFactory.getLogger(MetricSeriesService.class);

    /**
     * 分桶聚合名（date_histogram）与桶内单值聚合名。
     */
    static final String HISTOGRAM_AGG = "histogram";
    static final String VALUE_AGG = "v";

    private final ElasticsearchClient client;
    private final VeritasProperties properties;
    private final QueryCache queryCache;
    private final SentinelGuard guard;
    private final QueryMetrics queryMetrics;

    public MetricSeriesService(ElasticsearchClient client, VeritasProperties properties,
                               QueryCache queryCache, SentinelGuard guard) {
        this(client, properties, queryCache, guard,
                QueryMetrics.NOOP);
    }

    public MetricSeriesService(ElasticsearchClient client, VeritasProperties properties,
                               QueryCache queryCache, SentinelGuard guard,
                               QueryMetrics queryMetrics) {
        this.client = client;
        this.properties = properties;
        this.queryCache = queryCache;
        this.guard = guard;
        this.queryMetrics = queryMetrics;
    }

    /**
     * 执行序列查询（请求经校验；未配置映射/存储故障抛 BizException 40001/50001）。
     *
     * <p>防护链（任务 17）：Caffeine 缓存（key 含 interval/percentile）→
     * ES 主路径（熔断埋点——序列无实时层降级路径，熔断打开直返 50001）。
     */
    public MetricSeriesResult series(MetricSeriesRequest request) {
        String indexPattern;
        String durationField;
        if (request.percentile() != null) {
            VeritasProperties.PercentileMapping mapping =
                    properties.getQuery().getPercentileMapping().get(request.metric());
            if (mapping == null) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: 指标 [" + request.metric()
                                + "] 未配置 percentile 口径映射（veritas.query.percentile-mapping）");
            }
            indexPattern = mapping.getIndexPrefix();
            durationField = mapping.getDurationField();
        } else {
            indexPattern = MetricQueryService.INDEX_PATTERN;
            durationField = null;
        }
        QueryCacheKey key = QueryCacheKey.forSeries(request.metric(), request.from(),
                request.to(), Agg.SUM.name(), request.labels(),
                request.percentile() == null ? null : request.percentile().name(),
                request.interval().name());
        MetricSeriesResult cached = queryCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        try {
            List<SeriesPoint> points = guard.guarded(SentinelGuard.ES_RESOURCE, () -> {
                try {
                    return esSeries(request, indexPattern, durationField);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            MetricSeriesResult fresh = new MetricSeriesResult(request.metric(),
                    request.interval().apiName(), points, false);
            queryCache.put(key, fresh);
            return fresh;
        } catch (SentinelGuard.CircuitOpenException e) {
            queryMetrics.circuitOpen();
            LOG.warn("[series] ES 熔断保护中，序列查询暂不可用: metric={} interval={}",
                    request.metric(), request.interval());
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（ES 熔断保护中，序列查询暂不可用）", e);
        } catch (UncheckedIOException e) {
            LOG.warn("[series] ES 序列查询失败: metric={} interval={}",
                    request.metric(), request.interval(), e.getCause());
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（序列查询 ES 失败）", e.getCause());
        }
    }

    /**
     * ES 主路径：date_histogram(ts, fixed_interval) 分桶；指标口径桶内 sum
     * （counter 增量语义），分位数口径桶内 percentiles（仅请求档位 percents）。
     * 事件口径只按时间窗过滤（labels 维度过滤属任务 16 检索面）。
     */
    private List<SeriesPoint> esSeries(MetricSeriesRequest request, String indexPattern,
                                       String durationField) throws IOException {
        SearchRequest.Builder builder = new SearchRequest.Builder()
                .index(indexPattern)
                .size(0)
                .query(q -> q.bool(bool -> {
                    if (durationField == null) {
                        bool.filter(f -> f.term(t -> t.field("metric").value(request.metric())));
                        if (request.app() != null) {
                            bool.filter(f -> f.term(t -> t.field("app").value(request.app())));
                        }
                        request.labels().forEach((k, v) -> {
                            if ("app".equals(k)) {
                                return; // 保留键已在 app 字段路由（防直构请求重复过滤）
                            }
                            bool.filter(f -> f.term(t -> t.field("labels." + k).value(v)));
                        });
                    }
                    bool.filter(f -> f.range(r -> r.field("ts")
                            .gte(JsonData.of(request.from())).lte(JsonData.of(request.to()))));
                    return bool;
                }));
        if (durationField == null) {
            builder.aggregations(HISTOGRAM_AGG, a -> a
                    .dateHistogram(d -> d.field("ts")
                            .fixedInterval(t -> t.time(request.interval().esFixedInterval())))
                    .aggregations(VALUE_AGG, s -> s.sum(x -> x.field("value"))));
        } else {
            List<Double> percents = List.of(request.percentile().value());
            builder.aggregations(HISTOGRAM_AGG, a -> a
                    .dateHistogram(d -> d.field("ts")
                            .fixedInterval(t -> t.time(request.interval().esFixedInterval())))
                    .aggregations(VALUE_AGG, p -> p.percentiles(x -> x
                            .field(durationField).percents(percents))));
        }
        SearchResponse<Object> resp = client.search(builder.build(), Object.class);
        Map<String, Aggregate> aggs = resp.aggregations();
        if (aggs == null || aggs.isEmpty()) {
            return List.of(); // 索引不存在/无数据 → 空序列正常返回
        }
        Aggregate histogramAgg = aggs.get(HISTOGRAM_AGG);
        if (histogramAgg == null || !histogramAgg.isDateHistogram()) {
            return List.of();
        }
        DateHistogramAggregate histogram = histogramAgg.dateHistogram();
        List<SeriesPoint> points = new ArrayList<>();
        for (DateHistogramBucket bucket : histogram.buckets().array()) {
            points.add(new SeriesPoint(bucket.key(), bucketValue(bucket.aggregations())));
        }
        return points;
    }

    /**
     * 桶内单值读取：sum 或 percentiles（单档 percents 取首个值；兼容 ES 默认
     * keyed 与 array 两种响应形态——8.13 默认 keyed，值为字符串需 parse）；
     * 聚合体缺失 → null（不误报 0）。
     */
    private static Double bucketValue(Map<String, Aggregate> bucketAggs) {
        Aggregate agg = bucketAggs == null ? null : bucketAggs.get(VALUE_AGG);
        if (agg == null) {
            return null;
        }
        if (agg.isSum()) {
            return agg.sum().value();
        }
        if (agg.isTdigestPercentiles()) {
            Percentiles values = agg.tdigestPercentiles().values();
            if (values.isArray()) {
                List<ArrayPercentilesItem> items = values.array();
                return items.isEmpty() ? null : items.get(0).value();
            }
            Map<String, String> keyed = values.keyed();
            return keyed.isEmpty() ? null : Double.parseDouble(keyed.values().iterator().next());
        }
        return null;
    }
}
