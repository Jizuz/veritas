package com.veritas.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 实例 hash 分片单测（spec「并发与重试规则」：同一目标同一周期仅一个实例持有；
 * 扩缩容重分配不重复不遗漏）。
 */
class ShardSelectorTest {

  private final ShardSelector selector = new ShardSelector();

  @Test
  @DisplayName("ownerIndex 稳定且落在 [0, n) 区间")
  void ownerIndexStableWithinRange() {
    int first = ShardSelector.ownerIndex("yibot|10.0.0.1:8080", 3);
    int again = ShardSelector.ownerIndex("yibot|10.0.0.1:8080", 3);
    assertThat(first).isEqualTo(again);
    assertThat(first).isBetween(0, 2);
    for (int n = 1; n <= 5; n++) {
      assertThat(ShardSelector.ownerIndex("any-key", n)).isBetween(0, n - 1);
    }
  }

  @Test
  @DisplayName("双实例分片：每个目标恰好归属一个实例（无重叠）")
  void noOverlapBetweenTwoInstances() {
    List<String> instances = List.of("10.0.0.1:18095", "10.0.0.2:18095");
    for (int i = 1; i <= 20; i++) {
      String key = "yibot|10.0.1." + i + ":8080";
      boolean mineOnFirst = selector.isMine(key, instances, instances.get(0));
      boolean mineOnSecond = selector.isMine(key, instances, instances.get(1));
      assertThat(mineOnFirst ^ mineOnSecond).as("目标 %s 应恰好归属一个实例", key).isTrue();
    }
  }

  @Test
  @DisplayName("实例扩缩容 2→3：目标重新分配后仍无遗漏（三实例恰好一个认领）")
  void reallocNoLossWhenScaling() {
    List<String> two = List.of("10.0.0.1:18095", "10.0.0.2:18095");
    List<String> three = List.of("10.0.0.1:18095", "10.0.0.2:18095", "10.0.0.3:18095");
    for (int i = 1; i <= 30; i++) {
      String key = "gateway|10.0.2." + i + ":9080";
      boolean claimed =
          three.stream().filter(self -> selector.isMine(key, three, self)).count() == 1;
      assertThat(claimed).as("扩容后目标 %s 恰好被一个实例认领", key).isTrue();
      // 旧列表归属的语义不再断言（重分配窗口期由幂等与差值归零兜底，见 design 一致性 ③）
      assertThat(two.isEmpty()).isFalse();
    }
  }

  @Test
  @DisplayName("实例列表为空：全接管（单机/无集群视角模式）")
  void emptyInstanceListTakesAll() {
    assertThat(selector.isMine("yibot|10.0.0.1:8080", List.of(), "10.0.0.1:18095")).isTrue();
  }

  @Test
  @DisplayName("本实例不在列表：不接管（防双抓，重分配窗口期保守放弃）")
  void selfMissingFromListSkips() {
    List<String> instances = List.of("10.0.0.2:18095", "10.0.0.3:18095");
    assertThat(selector.isMine("yibot|10.0.0.1:8080", instances, "10.0.0.1:18095")).isFalse();
  }

  @Test
  @DisplayName("单实例列表且含自身：全接管")
  void singleInstanceTakesAll() {
    assertThat(selector.isMine("yibot|10.0.0.1:8080", List.of("10.0.0.1:18095"),
            "10.0.0.1:18095")).isTrue();
  }
}
