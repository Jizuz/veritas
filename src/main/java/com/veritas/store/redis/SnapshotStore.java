package com.veritas.store.redis;

import com.veritas.compute.MetricSnapshot;

/**
 * 快照存储（design「Redis缓存设计」`metrics:last:{app}:{instance}`）：Hash，
 * field=`{metric}|{labels_hash}`，value=JSON `{"v","ts"}`，无 TTL——增量计算基线。
 *
 * <p>消费侧原子序列（读快照 → 差值 → 写 ES → 推进快照 → ACK）的第一步与最后一步；
 * 接口独立封装，供存储消费者与 fallback 直写路径复用。
 */
public interface SnapshotStore {

  /** Hash key：`metrics:last:{app}:{instance}`。 */
  static String lastKey(String app, String instance) {
    return "metrics:last:" + app + ":" + instance;
  }

  /** Hash field：`{metric}|{labels_hash}`（同 series 差值链的定位粒度）。 */
  static String field(String metric, String labelsHash) {
    return metric + "|" + labelsHash;
  }

  /** 读取上次快照（null = 首采无基线；实例重启后从 Redis 恢复，增量不重复不断档）。 */
  MetricSnapshot read(String app, String instance, String metric, String labelsHash);

  /** 推进快照（design「单调递增才推进」——推进与否由 DeltaCalculator.advance 判定）。 */
  void advance(String app, String instance, String metric, String labelsHash,
      MetricSnapshot snapshot);
}
