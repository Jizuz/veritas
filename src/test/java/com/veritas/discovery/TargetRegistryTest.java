package com.veritas.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.config.VeritasProperties;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 目标注册表单测（spec「主流程」：发现新注册服务与静态目标清单合并，服务注销移出；
 * 分片过滤出本实例目标）。
 */
class TargetRegistryTest {

  private final VeritasProperties properties = new VeritasProperties();

  // ---- 静态清单解析 ----

  @Test
  @DisplayName("静态清单解析：app@host:port 与裸 host:port 两种形态")
  void staticTargetsParsed() {
    List<MetricTarget> targets = TargetRegistry.parseStaticTargets(
        List.of("apisix@10.1.1.1:19080", "10.1.1.2:9090", " demo@10.1.1.3:8080 "));
    assertThat(targets).hasSize(3);
    assertThat(targets.get(0).app()).isEqualTo("apisix");
    assertThat(targets.get(0).host()).isEqualTo("10.1.1.1");
    assertThat(targets.get(0).port()).isEqualTo(19080);
    assertThat(targets.get(0).source()).isEqualTo(MetricTarget.Source.STATIC);
    assertThat(targets.get(1).app()).isEqualTo("10.1.1.2");
    assertThat(targets.get(2).app()).isEqualTo("demo"); // 空白容错 trim
  }

  @Test
  @DisplayName("静态清单非法条目跳过：缺端口/非数字端口/空段，不影响合法条目")
  void invalidStaticEntriesSkipped() {
    List<MetricTarget> targets = TargetRegistry.parseStaticTargets(
        List.of("good@10.1.1.1:8080", "no-port", "10.1.1.1:", ":8080", "x:notaport",
            "  ", ""));
    assertThat(targets).hasSize(1);
    assertThat(targets.get(0).host()).isEqualTo("10.1.1.1");
  }

  // ---- 合并与去重 ----

  @Test
  @DisplayName("动态 + 静态合并：instanceKey 去重，静态优先")
  void mergeDedupStaticFirst() {
    MetricTarget fromNacos =
        new MetricTarget("yibot", "10.1.1.3", 8080, MetricTarget.Source.NACOS);
    MetricTarget staticSame =
        new MetricTarget("yibot", "10.1.1.3", 8080, MetricTarget.Source.STATIC);
    MetricTarget other =
        new MetricTarget("uccenter", "10.1.1.4", 8081, MetricTarget.Source.NACOS);
    List<MetricTarget> merged = TargetRegistry.merge(
        List.of(fromNacos, other), List.of(staticSame));
    assertThat(merged).hasSize(2);
    assertThat(merged.stream()
        .filter(t -> t.instanceKey().equals("yibot|10.1.1.3:8080"))
        .findFirst()).hasValueSatisfying(t ->
        assertThat(t.source()).isEqualTo(MetricTarget.Source.STATIC));
  }

  // ---- refresh 全链（发现 + 合并 + 分片）----

  @Test
  @DisplayName("refresh 合并动态与静态并按分片过滤：双实例并集=全集、交集=空")
  void refreshShardFiltersTargets() {
    properties.getScrape().getTargets().add("s0@10.0.0.10:8080");
    for (int i = 1; i <= 7; i++) {
      properties.getScrape().getTargets().add("s" + i + "@10.0.0.10:80" + (80 + i));
    }
    FakeDiscoverer discoverer = new FakeDiscoverer();
    discoverer.next = List.of(
        new MetricTarget("yibot", "10.0.0.20", 8080, MetricTarget.Source.NACOS),
        new MetricTarget("yibot", "10.0.0.21", 8080, MetricTarget.Source.NACOS));

    List<String> cluster = List.of("10.9.0.1:18095", "10.9.0.2:18095");
    TargetRegistry first = new TargetRegistry(discoverer, properties, new ShardSelector(),
        new FakeClusterView(cluster.get(0), cluster));
    TargetRegistry second = new TargetRegistry(discoverer, properties, new ShardSelector(),
        new FakeClusterView(cluster.get(1), cluster));

    List<MetricTarget> mineOnFirst = first.refresh();
    List<MetricTarget> mineOnSecond = second.refresh();

    assertThat(mineOnFirst.size() + mineOnSecond.size()).isEqualTo(10); // 8 静态 + 2 动态
    List<String> keysFirst = mineOnFirst.stream().map(MetricTarget::instanceKey).toList();
    List<String> keysSecond = mineOnSecond.stream().map(MetricTarget::instanceKey).toList();
    assertThat(keysFirst).doesNotContainAnyElementsOf(keysSecond); // 无重叠
    assertThat(first.current()).isEqualTo(mineOnFirst); // 快照一致
  }

  @Test
  @DisplayName("服务注销：discoverer 返回移除后 refresh 不再包含该目标")
  void unregisterRemovesTarget() {
    properties.getScrape().getTargets().add("apisix@10.0.0.30:19080");
    FakeDiscoverer discoverer = new FakeDiscoverer();
    discoverer.next = List.of(
        new MetricTarget("yibot", "10.0.0.40", 8080, MetricTarget.Source.NACOS));
    TargetRegistry registry = new TargetRegistry(discoverer, properties, new ShardSelector(),
        new FakeClusterView("10.9.0.1:18095", List.of()));

    assertThat(registry.refresh()).hasSize(2); // 单实例模式全接管
    discoverer.next = List.of(); // yibot 注销
    List<MetricTarget> after = registry.refresh();
    assertThat(after).hasSize(1);
    assertThat(after.get(0).app()).isEqualTo("apisix");
    assertThat(registry.current()).isEqualTo(after);
  }

  @Test
  @DisplayName("无动态无静态：refresh 返回空")
  void emptyInputsGiveEmpty() {
    TargetRegistry registry = new TargetRegistry(new FakeDiscoverer(), properties,
        new ShardSelector(), new FakeClusterView("10.9.0.1:18095", List.of()));
    assertThat(registry.refresh()).isEmpty();
    assertThat(registry.current()).isEmpty();
  }

  // ---- 测试替身 ----

  private static final class FakeDiscoverer implements AppInstanceDiscoverer {
    private List<MetricTarget> next = List.of();

    @Override
    public List<MetricTarget> listInstances() {
      return next;
    }
  }

  private record FakeClusterView(String self, List<String> instances)
      implements VeritasClusterView {

    @Override
    public String selfKey() {
      return self;
    }

    @Override
    public List<String> veritasInstanceKeys() {
      return instances;
    }
  }
}
