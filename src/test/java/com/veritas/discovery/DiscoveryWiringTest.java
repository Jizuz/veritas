package com.veritas.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * discovery 装配测试（test profile：Nacos 发现关闭 → 空实现装配 + TargetRegistry 可用）。
 */
@SpringBootTest(properties = {
    "spring.profiles.active=test",
    "veritas.scrape.targets=demo@10.0.0.1:8080,apisix@10.0.0.2:19080"
})
class DiscoveryWiringTest {

  @Autowired
  private TargetRegistry registry;

  @Autowired
  private ShardSelector shardSelector;

  @Autowired
  private AppInstanceDiscoverer discoverer;

  @Autowired
  private VeritasClusterView clusterView;

  @Test
  @DisplayName("discovery 组件全部装配（test profile 走空实现路径）")
  void discoveryBeansWired() {
    assertThat(registry).isNotNull();
    assertThat(shardSelector).isNotNull();
    assertThat(discoverer).isNotNull();
    assertThat(clusterView).isNotNull();
  }

  @Test
  @DisplayName("Nacos 关闭时空发现器装配：listInstances 返回空")
  void noopDiscovererWhenDiscoveryDisabled() {
    assertThat(discoverer.listInstances()).isEmpty();
  }

  @Test
  @DisplayName("端到端：静态清单经 refresh 进入本实例目标快照")
  void staticTargetsFlowThroughRefresh() {
    assertThat(registry.refresh())
        .extracting(MetricTarget::app, MetricTarget::port)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple("demo", 8080),
            org.assertj.core.groups.Tuple.tuple("apisix", 19080));
    assertThat(registry.current()).hasSize(2);
  }
}
