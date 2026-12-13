package com.veritas.lifecycle;

import java.time.Duration;

/**
 * 停机步骤（任务 19，design「优雅停机」）：名称 + 动作 + 超时预算。
 * 协调器依序执行：单步异常不阻断后续；超预算越步（未完成动作由 MQ 持久化重放兜底）。
 */
public record ShutdownStep(String name, Runnable action, Duration timeout) {
}