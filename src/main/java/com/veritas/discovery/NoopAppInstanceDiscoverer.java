package com.veritas.discovery;

import java.util.List;

/**
 * 服务发现关闭（test/基线）时的空实现：无动态目标。
 */
public class NoopAppInstanceDiscoverer implements AppInstanceDiscoverer {

  @Override
  public List<MetricTarget> listInstances() {
    return List.of();
  }
}
