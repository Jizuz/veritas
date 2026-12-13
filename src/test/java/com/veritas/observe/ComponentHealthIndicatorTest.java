package com.veritas.observe;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

/**
 * 组件探针（任务 18 红阶段）：ping 成功 UP（带组件名 detail）、失败 DOWN（带原因）。
 */
class ComponentHealthIndicatorTest {

    @Test
    @DisplayName("ping 成功 → UP 并附组件名 detail")
    void upWhenPingSucceeds() {
        ComponentHealthIndicator indicator =
                new ComponentHealthIndicator("esStore", () -> Boolean.TRUE);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsKey("esStore");
    }

    @Test
    @DisplayName("ping 失败 → DOWN 并附失败原因")
    void downWhenPingThrows() {
        ComponentHealthIndicator indicator = new ComponentHealthIndicator(
                "esStore", () -> {
            throw new IOException("connection refused");
        });

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(String.valueOf(health.getDetails())).contains("connection refused");
    }
}
