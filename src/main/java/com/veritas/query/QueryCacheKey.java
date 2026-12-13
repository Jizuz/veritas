package com.veritas.query;

import java.util.Map;

/**
 * 查询缓存 key（design：缓存 key = metric+from+to+agg+labels+percentile，
 * 序列请求另含 interval——不同分桶粒度/档位的序列天然分 key）。
 * record 相等性按字段内容（labels 为内容相等）。
 *
 * @param metric     指标名
 * @param from/to    时间窗（epoch millis）
 * @param agg        聚合方式（query）或桶内聚合口径（series 恒 SUM）
 * @param labels     label 过滤（内容相等序无关）
 * @param percentile 分位数档位（query 无 → null）
 * @param interval   序列分桶粒度（query 无 → null）
 */
public record QueryCacheKey(
        String metric,
        long from,
        long to,
        String agg,
        Map<String, String> labels,
        String percentile,
        String interval) {

    /**
     * 聚合查询 key（percentile/interval 不适用 → null）。
     */
    public static QueryCacheKey forQuery(String metric, long from, long to, String agg,
                                         Map<String, String> labels) {
        return new QueryCacheKey(metric, from, to, agg, Map.copyOf(labels), null, null);
    }

    /**
     * 序列查询 key（含 percentile 档位与 interval 粒度）。
     */
    public static QueryCacheKey forSeries(String metric, long from, long to, String agg,
                                          Map<String, String> labels, String percentile, String interval) {
        return new QueryCacheKey(metric, from, to, agg, Map.copyOf(labels),
                percentile, interval);
    }
}
