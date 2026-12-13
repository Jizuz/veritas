package com.veritas.scrape;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.config.VeritasProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 目标健康状态机单测（tasks.md 任务6：连续 N 失败 → unhealthy，每 M 轮探测恢复；
 * design「抓取侧降级」恢复后自动复抓）。
 */
class TargetHealthTest {

  private final VeritasProperties properties = new VeritasProperties();
  private final MeterRegistry registry = new SimpleMeterRegistry();

  private TargetHealth newHealth(int failureThreshold, int probeInterval) {
    properties.getScrape().setFailureThreshold(failureThreshold);
    properties.getScrape().setProbeInterval(probeInterval);
    return new TargetHealth(properties, registry);
  }

  @Test
  @DisplayName("未知目标初始 healthy：shouldScrape 恒 true")
  void unknownTargetInitiallyHealthy() {
    TargetHealth health = newHealth(3, 5);
    assertThat(health.shouldScrape("demo|10.0.0.1:8080")).isTrue();
    assertThat(health.isHealthy("demo|10.0.0.1:8080")).isTrue();
  }

  @Test
  @DisplayName("连续失败未达阈值（2 < 3）仍 healthy")
  void failuresBelowThresholdStayHealthy() {
    TargetHealth health = newHealth(3, 5);
    health.onResult("t1", false);
    health.onResult("t1", false);
    assertThat(health.isHealthy("t1")).isTrue();
    assertThat(health.shouldScrape("t1")).isTrue();
  }

  @Test
  @DisplayName("连续 3 次失败 → unhealthy：下一轮跳过抓取")
  void consecutiveFailuresBecomeUnhealthy() {
    TargetHealth health = newHealth(3, 5);
    health.onResult("t1", false);
    health.onResult("t1", false);
    health.onResult("t1", false);
    assertThat(health.isHealthy("t1")).isFalse();
    assertThat(health.shouldScrape("t1")).isFalse();
  }

  @Test
  @DisplayName("unhealthy 每探测间隔轮放行一次（interval=2 → false/true 交替）")
  void unhealthyProbesEveryIntervalRounds() {
    TargetHealth health = newHealth(1, 2);
    health.onResult("t1", false);
    assertThat(health.shouldScrape("t1")).isFalse(); // 第 1 轮跳过
    assertThat(health.shouldScrape("t1")).isTrue();  // 第 2 轮探测
    assertThat(health.shouldScrape("t1")).isFalse();
    assertThat(health.shouldScrape("t1")).isTrue();
  }

  @Test
  @DisplayName("探测成功 → 恢复 healthy 且失败计数清零（再失败 1 次仍 healthy）")
  void probeSuccessRecoversHealthy() {
    TargetHealth health = newHealth(3, 2);
    for (int i = 0; i < 3; i++) {
      health.onResult("t1", false);
    }
    health.shouldScrape("t1"); // 跳过
    health.shouldScrape("t1"); // 探测轮
    health.onResult("t1", true);
    assertThat(health.isHealthy("t1")).isTrue();
    health.onResult("t1", false); // 计数已清零，单次失败不回退
    assertThat(health.isHealthy("t1")).isTrue();
  }

  @Test
  @DisplayName("探测失败 → 保持 unhealthy，继续按间隔探测")
  void probeFailureStaysUnhealthy() {
    TargetHealth health = newHealth(2, 1);
    health.onResult("t1", false);
    health.onResult("t1", false);
    assertThat(health.shouldScrape("t1")).isTrue(); // interval=1 每轮探测
    health.onResult("t1", false);
    assertThat(health.isHealthy("t1")).isFalse();
  }

  @Test
  @DisplayName("veritas_targets_healthy gauge 注册且数值正确")
  void targetsHealthyGaugeRegistered() {
    TargetHealth health = newHealth(2, 5);
    health.onResult("bad|10.0.0.2:80", false);
    health.onResult("bad|10.0.0.2:80", false);
    health.onResult("good|10.0.0.1:80", true);
    assertThat(health.healthyCount()).isEqualTo(1);
    assertThat(registry.get("veritas_targets_healthy").gauge().value()).isEqualTo(1.0);
  }
}
