package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.util.Map;

/**
 * 序列查询请求（design API 契约 /api/metrics/series）：
 * metric + from/to（epoch millis）+ interval 分桶 + labels 过滤 + percentile 口径开关。
 *
 * @param metric     指标名（必）
 * @param from       窗口起点（epoch millis，含）
 * @param to         窗口终点（epoch millis，含）
 * @param interval   分桶粒度（1m/5m/1h/1d，缺省 1m）
 * @param labels     label 过滤（k=v；保留键 {@code app} 已提取，不在此 map）
 * @param app        由 labels 保留键提取的应用名（路由文档 app 字段）
 * @param percentile 指定 p50/p90/p99 则走事件明细口径；null 走指标增量文档口径
 */
public record MetricSeriesRequest(
        String metric,
        long from,
        long to,
        Interval interval,
        Map<String, String> labels,
        String app,
        Percentile percentile) {

    public MetricSeriesRequest {
        labels = labels == null ? Map.of() : Map.copyOf(labels);
        if (metric == null || metric.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [metric] 不能为空");
        }
        if (interval == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [interval] 不能为空");
        }
        if (from >= to) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 时间窗 [from, to]——from 必须早于 to");
        }
    }
}
