package com.veritas.discovery;

import java.util.List;

/**
 * 单机集群视角：无实例列表 → 分片全接管（test/基线：静态目标全归本实例）。
 */
public class StandaloneClusterView implements VeritasClusterView {

  private static final String STANDALONE_KEY = "standalone";

  @Override
  public String selfKey() {
    return STANDALONE_KEY;
  }

  @Override
  public List<String> veritasInstanceKeys() {
    return List.of();
  }
}
