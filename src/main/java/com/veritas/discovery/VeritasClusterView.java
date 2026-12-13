package com.veritas.discovery;

import java.util.List;

/**
 * veritas 自身集群视角（分片判定输入）：
 * selfKey = 本实例稳定标识（ip:port）；veritasInstanceKeys = 当前注册的全部 veritas 实例。
 */
public interface VeritasClusterView {

  /** 本实例 key（Nacos 注册地址）。 */
  String selfKey();

  /** veritas 实例 key 列表（含自身；顺序任意，分片前统一排序）。 */
  List<String> veritasInstanceKeys();
}
