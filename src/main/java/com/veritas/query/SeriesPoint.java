package com.veritas.query;

/**
 * 序列数据点（design 契约 points 元素）：{ts, value}——ts 为桶起点 epoch millis。
 *
 * @param ts    桶起点（epoch millis）
 * @param value 桶聚合值（空桶为 null）
 */
public record SeriesPoint(long ts, Double value) {
}
