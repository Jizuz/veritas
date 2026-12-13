package com.veritas.compute;

import java.util.OptionalDouble;

/**
 * 差值计算结果（消费侧：delta 有值 → 写 ES 增量文档；advance → 推进快照）。
 *
 * @param delta 区间增量（empty = 不产 ES 增量文档：首采 counter / 乱序旧采样 / 重复消费丢弃）
 * @param advance 是否推进快照（false = 快照不回退，design「单调递增才推进」）
 */
public record DeltaResult(OptionalDouble delta, boolean advance) {

  public boolean hasDelta() {
    return delta.isPresent();
  }
}
