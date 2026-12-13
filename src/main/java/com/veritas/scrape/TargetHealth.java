package com.veritas.scrape;

import com.veritas.config.VeritasProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 目标健康状态机（design「抓取侧降级」+ spec「并发与重试规则」）：
 * 连续 failure-threshold 次失败 → unhealthy；unhealthy 期间每 probe-interval 轮探测一次
 * （周期 = 1 次探测 + interval-1 次跳过），探测成功自动恢复复抓并清零计数；
 * 健康数暴露 gauge veritas_targets_healthy。
 */
public class TargetHealth {

  private final int failureThreshold;
  private final int probeInterval;
  private final Map<String, State> states = new ConcurrentHashMap<>();

  public TargetHealth(VeritasProperties properties, MeterRegistry registry) {
    this.failureThreshold = properties.getScrape().getFailureThreshold();
    this.probeInterval = Math.max(1, properties.getScrape().getProbeInterval());
    if (registry != null) {
      Gauge.builder("veritas_targets_healthy", this, TargetHealth::healthyCount)
          .description("抓取目标健康数")
          .register(registry);
    }
  }

  /** 本轮是否抓取该目标（healthy 恒抓；unhealthy 逢探测轮返回 true）。 */
  public boolean shouldScrape(String key) {
    State state = state(key);
    if (state.healthy) {
      return true;
    }
    // unhealthy：跳过 probe-interval-1 轮后放行一次探测
    if (state.probeCountdown > 0) {
      state.probeCountdown--;
      return false;
    }
    state.probeCountdown = probeInterval - 1; // 探测本轮，之后跳 interval-1 轮
    return true;
  }

  /** 上报一轮结果（仅网络/HTTP 失败计失败；解析失败不算，spec「解析失败目标保持健康」）。 */
  public void onResult(String key, boolean success) {
    State state = state(key);
    if (success) {
      state.consecutiveFailures = 0;
      state.healthy = true;
      state.probeCountdown = 0;
    } else {
      state.consecutiveFailures++;
      if (state.consecutiveFailures >= failureThreshold) {
        state.healthy = false;
        state.probeCountdown = probeInterval - 1;
      }
    }
  }

  public boolean isHealthy(String key) {
    return state(key).healthy;
  }

  /** 健康目标数（gauge veritas_targets_healthy）。 */
  public int healthyCount() {
    return (int) states.values().stream().filter(s -> s.healthy).count();
  }

  private State state(String key) {
    return states.computeIfAbsent(key, k -> new State());
  }

  /** 目标状态：失败计数 + 健康 + 探测倒计时（调度器单线程驱动，volatile 弱同步）。 */
  private static final class State {
    private volatile int consecutiveFailures;
    private volatile boolean healthy = true;
    private volatile int probeCountdown;
  }
}

