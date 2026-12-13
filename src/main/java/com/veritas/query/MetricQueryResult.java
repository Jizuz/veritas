package com.veritas.query;

/**
 * 聚合查询结果（design data 契约）：{metric, agg, from, to, value, degraded}。
 *
 * @param value    聚合值；指标不存在/窗口无数据/实时层缺 key → null（正常空返回，code=0）
 * @param degraded true = ES 快照层不可用、实时层兜底返回（不报错，spec 降级语义）
 */
public record MetricQueryResult(
        String metric,
        String agg,
        long from,
        long to,
        Double value,
        boolean degraded) {
}
