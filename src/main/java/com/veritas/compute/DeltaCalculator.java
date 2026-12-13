package com.veritas.compute;

import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import java.util.OptionalDouble;

/**
 * 差值计算器（design「存储设计」快照推进保护矩阵，全链正确性核心）：
 * 纯函数，消费侧原子序列「读快照 → 差值 → 写 ES → 推进快照」的第二步。
 *
 * <ul>
 *   <li>首采：counter 无基线不产增量（防全量误报为增量），gauge 直采出值，均建立快照；
 *   <li>乱序/重复（ts ≤ 快照 ts）：丢弃不写、快照不回退（单调保护；重复消费差值 0 的来源）；
 *   <li>counter 归零（v &lt; 快照值且 ts 新）：差值记 0，以当前值重建基线（spec 归零口径）；
 *   <li>正常：counter 差值 = v - last（含 v 相等记 0），gauge 直采最新值。
 * </ul>
 */
public final class DeltaCalculator {

  private DeltaCalculator() {}

  /**
   * @param snapshot 上次快照（null = 首采）
   * @param sample 待计算采样（counter 语义：COUNTER / HISTOGRAM_COUNT / HISTOGRAM_SUM）
   */
  public static DeltaResult delta(MetricSnapshot snapshot, ParsedSample sample) {
    if (snapshot == null) {
      // 首采：counter 无基线不产增量（防全量误报为增量），gauge 直采出值，均建立快照
      if (sample.kind() == SampleKind.GAUGE) {
        return new DeltaResult(OptionalDouble.of(sample.value()), true);
      }
      return new DeltaResult(OptionalDouble.empty(), true);
    }
    if (sample.ts() <= snapshot.ts()) {
      // 乱序旧采样/同轮重复：丢弃不写，快照不回退（design「单调递增才推进」；
      // 重复消费差值 0 的来源：同 ts 同 v → 第二次无增量文档）
      return new DeltaResult(OptionalDouble.empty(), false);
    }
    if (sample.kind() == SampleKind.GAUGE) {
      // gauge 直采最新值（即时语义，值下降合法）
      return new DeltaResult(OptionalDouble.of(sample.value()), true);
    }
    if (sample.value() < snapshot.value()) {
      // counter 归零（被采集应用重启）：差值记 0，以当前值重建基线（spec metric-collection 归零口径）
      return new DeltaResult(OptionalDouble.of(0.0), true);
    }
    // 正常差值（v 相等记 0，维持序列连续）；histogram _count/_sum 单调累计同 counter 语义
    return new DeltaResult(
        OptionalDouble.of(sample.value() - snapshot.value()), true);
  }
}
