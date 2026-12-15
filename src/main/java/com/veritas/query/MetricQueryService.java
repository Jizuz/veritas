package com.veritas.query;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import com.veritas.observe.QueryMetrics;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.common.LabelsHash;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.store.redis.RealtimeWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 指标聚合查询服务（spec metric-query 主流程）：
 * 口径路由——realtime=true 走实时层直读（RealtimeWriter，秒级 gauge）；
 * 否则 ES `mon-metric-*` 增量文档聚合（sum/avg/max/count，label 过滤 + 时间窗）。
 *
 * <p>降级链：ES 不可用 → 实时层可读则返回实时值 + degraded=true（code=0 不报错）；
 * 两层均不可用/不可读 → 50001。指标不存在 → value=null 正常空返回。
 *
 * <p>口径注：counter 类在写入侧已差值为「区间增量文档」，聚合侧直接 sum/avg/max 即
 * 区间口径（累计值语义由实时层承载）；kind=total 的费用派生文档不重复计入。
 */
public class MetricQueryService {

    private static final Logger LOG = LoggerFactory.getLogger(MetricQueryService.class);

    /**
     * ES 查询索引（按日滚动模板的通配形态，跨日窗口一次覆盖）。
     */
    static final String INDEX_PATTERN = "mon-metric-*";
    /**
     * 聚合名（count 走 hits.total，不建聚合体）。
     */
    static final String AGG_NAME = "v";
    /**
     * 慢指标档位（design §3.1：③ 档只放 T+1 日报位）。
     */
    static final int SLOW_METRIC_TIER = 3;

    private final ElasticsearchClient client;
    private final RealtimeWriter realtimeWriter;
    private final VeritasProperties properties;
    private final QueryCache queryCache;
    private final SentinelGuard guard;
    private final QueryMetrics queryMetrics;

    public MetricQueryService(ElasticsearchClient client, RealtimeWriter realtimeWriter,
                              VeritasProperties properties, QueryCache queryCache,
                              SentinelGuard guard) {
        this(client, realtimeWriter, properties, queryCache, guard,
                QueryMetrics.NOOP);
    }

    public MetricQueryService(ElasticsearchClient client, RealtimeWriter realtimeWriter,
                              VeritasProperties properties, QueryCache queryCache,
                              SentinelGuard guard,
                              QueryMetrics queryMetrics) {
        this.client = client;
        this.realtimeWriter = realtimeWriter;
        this.properties = properties;
        this.queryCache = queryCache;
        this.guard = guard;
        this.queryMetrics = queryMetrics;
    }

    /**
     * 执行聚合查询（请求经校验；非法抛 BizException 40001）。
     *
     * <p>防护链（任务 17）：非 realtime 查询先查 Caffeine 缓存（五元组 key）；
     * miss 走 ES（熔断埋点——打开期间不碰 ES 直落降级）；降级结果（degraded）
     * 不回写缓存。realtime 查询恒直读实时层（旁路缓存）。
     */
    public MetricQueryResult aggregate(MetricQueryRequest request) {
        SlowMetricRegistry.SlowMetric slow = SlowMetricRegistry.find(request.metric())
                .orElse(null);
        if (request.realtime()) {
            if (slow != null) {
                // 慢指标本质 T+1（design §3.1 面板分层铁律）：无实时层，禁止实时位读取
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: 慢指标 [" + request.metric() + "] 无实时层（慢指标只放 T+1 日报位）");
            }
            OptionalDouble latest = readRealtime(request);
            return result(request, latest.isPresent() ? latest.getAsDouble() : null, false);
        }
        QueryCacheKey key = QueryCacheKey.forQuery(request.metric(), request.from(),
                request.to(), request.agg().name(), request.labels());
        MetricQueryResult cached = queryCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        MetricQueryResult fresh = slow != null
                ? slowAggregate(request, slow)
                : queryEs(request);
        if (!fresh.degraded()) {
            queryCache.put(key, fresh);
        }
        return fresh;
    }

    /**
     * 慢指标聚合（spec slow-metric-aggregation）：事件明细索引上的均值/占比口径。
     *
     * <p>与指标增量路径的差异：目标索引为事件域（mon-eval-* / mon-feedback-*）、
     * 值字段为事件文档的数值字段、eval 域只聚合 status=ok 的文档（失败样本不稀释指标）。
     * 慢指标**无实时层兜底**——ES 不可用时直接报存储不可用（不静默降级为 0）。
     */
    private MetricQueryResult slowAggregate(MetricQueryRequest request,
                                            SlowMetricRegistry.SlowMetric slow) {
        validateDimensions(request, slow);
        try {
            SlowAggregate aggregate = guard.guarded(SentinelGuard.ES_RESOURCE, () -> {
                try {
                    return esSlowAggregate(request, slow);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return slowResult(request, slow, aggregate);
        } catch (SentinelGuard.CircuitOpenException e) {
            LOG.warn("[query] ES 熔断保护中，慢指标不可用: metric={}", request.metric());
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（ES 熔断保护中，慢指标无实时层兜底）", e);
        } catch (UncheckedIOException e) {
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（ES 读取失败）", e.getCause());
        }
    }

    /**
     * 维度白名单校验（非法键 → 40001，指明允许清单）。
     */
    private static void validateDimensions(MetricQueryRequest request,
                                           SlowMetricRegistry.SlowMetric slow) {
        for (String key : request.labels().keySet()) {
            if (!slow.dimensionKeys().contains(key)) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: 维度键 [" + key + "] 不在慢指标 [" + slow.metric()
                                + "] 的允许维度内（允许: " + slow.dimensionKeys() + "）");
            }
        }
    }

    /**
     * 慢指标 ES 聚合主路径：时间窗 + 维度过滤 + 单值聚合（样本量取 hits.total）。
     */
    private SlowAggregate esSlowAggregate(MetricQueryRequest request,
                                          SlowMetricRegistry.SlowMetric slow)
            throws IOException {
        SearchRequest.Builder builder = new SearchRequest.Builder()
                .index(slow.indexPattern())
                .size(0)
                .trackTotalHits(t -> t.enabled(true))
                .query(q -> q.bool(bool -> {
                    bool.filter(f -> f.range(r -> r.field("ts")
                            .gte(JsonData.of(request.from())).lte(JsonData.of(request.to()))));
                    if (slow.requireStatusOk()) {
                        bool.filter(f -> f.term(t -> t.field("status").value("ok")));
                    }
                    request.labels().forEach((k, v) ->
                            bool.filter(f -> f.term(t -> t.field(k).value(v))));
                    return bool;
                }));
        switch (request.agg()) {
            case SUM -> builder.aggregations(AGG_NAME, a -> a.sum(s -> s.field(slow.valueField())));
            case AVG -> builder.aggregations(AGG_NAME, a -> a.avg(s -> s.field(slow.valueField())));
            case MAX -> builder.aggregations(AGG_NAME, a -> a.max(s -> s.field(slow.valueField())));
            case COUNT -> {
                // count 口径 = 窗口内命中文档数（hits.total），无需聚合体
            }
        }
        SearchResponse<Object> resp = client.search(builder.build(), Object.class);
        long hits = resp.hits().total() == null ? 0L : resp.hits().total().value();
        if (hits == 0L) {
            return new SlowAggregate(0L, null);
        }
        Map<String, Aggregate> aggs = resp.aggregations();
        Double value = switch (request.agg()) {
            case SUM -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).sum().value();
            case AVG -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).avg().value();
            case MAX -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).max().value();
            case COUNT -> (double) hits;
        };
        return new SlowAggregate(hits, value);
    }

    /**
     * 慢指标聚合结果（样本量 + 档位 3——T+1 日报位）。
     */
    private static MetricQueryResult slowResult(MetricQueryRequest request,
                                                 SlowMetricRegistry.SlowMetric slow,
                                                 SlowAggregate aggregate) {
        return new MetricQueryResult(request.metric(), request.agg().name(),
                request.from(), request.to(), aggregate.value(), false,
                aggregate.sampleSize(), SLOW_METRIC_TIER);
    }

    /**
     * ES 主路径（Sentinel 熔断埋点）：慢调用/异常比例超阈值熔断打开期间
     * 不再触达 ES，直落实时层降级（degraded=true）。
     */
    private MetricQueryResult queryEs(MetricQueryRequest request) {
        try {
            Double value = guard.guarded(SentinelGuard.ES_RESOURCE, () -> {
                try {
                    return esAggregate(request);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return result(request, value, false);
        } catch (SentinelGuard.CircuitOpenException e) {
            queryMetrics.circuitOpen();
            LOG.warn("[query] ES 熔断保护中，直接降级实时层: metric={}", request.metric());
            return degrade(request, e);
        } catch (UncheckedIOException e) {
            LOG.warn("[query] ES 聚合失败，尝试实时层降级: metric={}", request.metric(),
                    e.getCause());
            return degrade(request, e.getCause());
        }
    }

    /**
     * ES 聚合主路径：bool filter（metric/ts 窗/app 保留键/label 子集）+ 单值聚合。
     */
    private Double esAggregate(MetricQueryRequest request) throws IOException {
        SearchRequest.Builder builder = new SearchRequest.Builder()
                .index(INDEX_PATTERN)
                .size(0)
                .trackTotalHits(t -> t.enabled(true))
                .query(q -> q.bool(bool -> {
                    bool.filter(f -> f.term(t -> t.field("metric").value(request.metric())));
                    bool.filter(f -> f.range(r -> r.field("ts")
                            .gte(JsonData.of(request.from())).lte(JsonData.of(request.to()))));
                    if (request.app() != null) {
                        bool.filter(f -> f.term(t -> t.field("app").value(request.app())));
                    }
                    request.labels().forEach((k, v) -> {
                        if ("app".equals(k)) {
                            return; // 保留键已在 app 字段路由（防直构请求重复过滤）
                        }
                        bool.filter(f -> f.term(t -> t.field("labels." + k).value(v)));
                    });
                    return bool;
                }));
        switch (request.agg()) {
            case SUM -> builder.aggregations(AGG_NAME, a -> a.sum(s -> s.field("value")));
            case AVG -> builder.aggregations(AGG_NAME, a -> a.avg(s -> s.field("value")));
            case MAX -> builder.aggregations(AGG_NAME, a -> a.max(s -> s.field("value")));
            case COUNT -> {
                // count 口径 = 窗口内命中文档数（hits.total），无需聚合体
            }
        }
        SearchResponse<Object> resp = client.search(builder.build(), Object.class);
        // 空窗判定走 hits.total（客户端聚合 value 为原始 double，null 会落成 0.0——
        // 无法区分「无数据」与「真为 0」，以文档数为诚实口径）
        long hits = resp.hits().total() == null ? 0L : resp.hits().total().value();
        if (hits == 0L) {
            return null;
        }
        Map<String, Aggregate> aggs = resp.aggregations();
        return switch (request.agg()) {
            case SUM -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).sum().value();
            case AVG -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).avg().value();
            case MAX -> aggs.isEmpty() ? null : aggs.get(AGG_NAME).max().value();
            case COUNT -> (double) hits;
        };
    }

    /**
     * 降级链：可定位 series（app 已给）且实时层可读 → 实时值 + degraded=true。
     */
    private MetricQueryResult degrade(MetricQueryRequest request, Throwable cause) {
        if (request.app() == null) {
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（ES 失败且查询未指明 app，无法降级定位实时层）", cause);
        }
        Map<String, String> effective = effectiveLabels(request);
        OptionalDouble latest = realtimeWriter.read(request.app(), request.metric(),
                LabelsHash.of(effective));
        if (latest.isEmpty()) {
            throw new BizException(ErrorCode.STORE_UNAVAILABLE,
                    "存储不可用（ES 与实时层均不可读）", cause);
        }
        return result(request, latest.getAsDouble(), true);
    }

    /**
     * 实时层直读：app 必需 + label 键须在白名单（高基数键不入查询面）。
     */
    private OptionalDouble readRealtime(MetricQueryRequest request) {
        if (request.app() == null) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: realtime 查询须以 labels 保留键 [app] 指明应用");
        }
        Map<String, String> effective = effectiveLabels(request);
        for (String key : effective.keySet()) {
            if (!properties.getLabels().getWhitelist().contains(key)) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: labels 键 [" + key + "] 不在白名单");
            }
        }
        return realtimeWriter.read(request.app(), request.metric(), LabelsHash.of(effective));
    }

    /**
     * 剔除 app 保留键后的 label 集（hash 成分与采集侧对齐——app 不是 label）。
     */
    private static Map<String, String> effectiveLabels(MetricQueryRequest request) {
        Map<String, String> effective = new LinkedHashMap<>(request.labels());
        effective.remove("app");
        return effective;
    }

    /**
     * 慢指标聚合中间结果（样本量 + 聚合值）。
     */
    private record SlowAggregate(long sampleSize, Double value) {
    }

    private static MetricQueryResult result(MetricQueryRequest request, Double value,
                                            boolean degraded) {
        return new MetricQueryResult(request.metric(), request.agg().name(),
                request.from(), request.to(), value, degraded);
    }
}
