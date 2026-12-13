package com.veritas.discovery;

import java.util.List;

/**
 * 实例 hash 分片（design「一致性策略」分片防重：目标（app+instance）hash 取模到 veritas 实例）。
 *
 * <p>纯函数、无状态：同一目标 + 同一实例列表在所有实例上判定一致 → 无重复抓取；
 * 实例列表变更后目标重新分配、不重复不遗漏。
 */
public class ShardSelector {

  /** 目标归属的实例下标（对排序后的实例列表取模；String.hashCode 规范固定，跨实例一致）。 */
  static int ownerIndex(String shardKey, int instanceCount) {
    return Math.floorMod(shardKey.hashCode(), instanceCount);
  }

  /**
   * 本实例是否负责该目标。
   *
   * <p>实例列表为空 → 全接管（单机/无集群视角模式）；本实例不在列表 → 不接管
   * （重分配窗口期保守放弃，防双抓——重叠窗口由确定性 _id 与差值归零兜底，见 design 一致性 ③）。
   *
   * @param sortedInstanceKeys 排序后的 veritas 实例 key 列表
   * @param selfKey 本实例 key
   */
  public boolean isMine(String shardKey, List<String> sortedInstanceKeys, String selfKey) {
    if (sortedInstanceKeys == null || sortedInstanceKeys.isEmpty()) {
      return true;
    }
    if (selfKey == null) {
      return false;
    }
    int selfIndex = sortedInstanceKeys.indexOf(selfKey);
    if (selfIndex < 0) {
      return false;
    }
    return ownerIndex(shardKey, sortedInstanceKeys.size()) == selfIndex;
  }
}
