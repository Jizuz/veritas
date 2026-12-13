package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.util.Map;

/**
 * 指标聚合查询请求（design API 契约 /api/metrics/query）：
 * metric + from/to（epoch millis）+ agg + labels 过滤 + realtime 开关。
 *
 * @param metric   指标名（必）
 * @param from     窗口起点（epoch millis，含）
 * @param to       窗口终点（epoch millis，含）
 * @param agg      聚合方式（sum/avg/max/count）
 * @param labels   label 过滤（k=v；保留键 {@code app} 路由文档 app 字段而非 labels map）
 * @param app      由 labels 保留键提取的应用名（realtime 路径定位实时层 key 必需）
 * @param realtime true 走实时层直读（秒级 gauge 类）；false 走 ES 分钟聚合
 */
public record MetricQueryRequest(
        String metric,
        long from,
        long to,
        Agg agg,
        Map<String, String> labels,
        String app,
        boolean realtime) {

    public MetricQueryRequest {
        labels = labels == null ? Map.of() : Map.copyOf(labels);
        if (metric == null || metric.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [metric] 不能为空");
        }
        if (agg == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [agg] 不能为空");
        }
        if (from >= to) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 时间窗 [from, to]——from 必须早于 to");
        }
    }
}
