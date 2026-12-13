package com.veritas.query;

import java.util.List;

/**
 * 序列查询结果（design 契约 data）：{metric, interval, points, degraded}。
 *
 * @param metric   指标名
 * @param interval 分桶粒度对外名（1m/5m/1h/1d）
 * @param points   时间序列（桶起点升序；空数据为空列表，正常空返回）
 * @param degraded 预留字段（任务 17 防护链熔断降级标记）
 */
public record MetricSeriesResult(
        String metric,
        String interval,
        List<SeriesPoint> points,
        boolean degraded) {

    public MetricSeriesResult {
        points = points == null ? List.of() : List.copyOf(points);
    }
}
