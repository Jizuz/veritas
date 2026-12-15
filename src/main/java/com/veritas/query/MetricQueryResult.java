package com.veritas.query;

/**
 * 聚合查询结果（design data 契约）：{metric, agg, from, to, value, degraded, sample_size, tier}。
 *
 * @param value      聚合值；指标不存在/窗口无数据/实时层缺 key → null（正常空返回，code=0）
 * @param degraded   true = ES 快照层不可用、实时层兜底返回（不报错，spec 降级语义）
 * @param sampleSize 参与聚合的文档数（慢指标口径填充；null = 非慢指标口径）
 * @param tier       指标档位（慢指标恒为 3——T+1 日报位；null = 未标注）
 */
public record MetricQueryResult(
        String metric,
        String agg,
        long from,
        long to,
        Double value,
        boolean degraded,
        Long sampleSize,
        Integer tier) {

  /**
   * 向后兼容构造（既有调用方六参）——样本量与档位缺省。
   */
  public MetricQueryResult(String metric, String agg, long from, long to,
                            Double value, boolean degraded) {
    this(metric, agg, from, to, value, degraded, null, null);
  }
}
