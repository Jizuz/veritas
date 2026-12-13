package com.veritas.observe;

import java.util.concurrent.Callable;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * 组件探针（任务 18）：包装 ping 可调用体为 HealthIndicator——
 * RocketMQ/Nacos 无现成 indicator，自写 ping 实现（design 要点）；
 * ES 用 client.ping()，Redis 复用 ComponentChecker。
 *
 * <p>归 readiness 组（liveness 只含进程存活态）——依赖故障摘流量不杀容器。
 */
public final class ComponentHealthIndicator implements HealthIndicator {

    private final String name;
    private final Callable<?> ping;

    public ComponentHealthIndicator(String name, Callable<?> ping) {
        this.name = name;
        this.ping = ping;
    }

    @Override
    public Health health() {
        try {
            ping.call();
            return Health.up().withDetail(name, "ping ok").build();
        } catch (Exception e) {
            return Health.down(e).withDetail(name, "ping failed").build();
        }
    }
}

