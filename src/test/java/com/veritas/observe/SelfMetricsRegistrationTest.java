package com.veritas.observe;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 自举指标注册冒烟（任务 18 红阶段，自测要点①）：应用上下文中
 * 全部 veritas_* 新指标名称存在（查询拒绝×2 reason、缓存命中/未命中、容量水位×3）。
 * test profile 无 ES → 容量水位采样失败为 NaN（未知语义），但名称已注册。
 */
@SpringBootTest(properties = {"spring.profiles.active=test"})
class SelfMetricsRegistrationTest {

    @Autowired
    MeterRegistry registry;

    @Test
    @DisplayName("查询防护链与容量水位指标全部注册（veritas_* 名称存在性）")
    void selfMetricsRegisteredInApplicationContext() {
        assertThat(registry.find(QueryMetrics.REJECTED)
                .tag("reason", QueryMetrics.REASON_RATE_LIMIT).counter())
                .as("限流拒绝计数").isNotNull();
        assertThat(registry.find(QueryMetrics.REJECTED)
                .tag("reason", QueryMetrics.REASON_CIRCUIT_OPEN).counter())
                .as("熔断拒绝计数").isNotNull();
        assertThat(registry.find(QueryMetrics.CACHE_HITS).functionCounter())
                .as("缓存命中计数").isNotNull();
        assertThat(registry.find(QueryMetrics.CACHE_MISSES).functionCounter())
                .as("缓存未命中计数").isNotNull();
        assertThat(registry.find(EsCapacityMetrics.INDEX_DOCS).gauge())
                .as("索引文档量水位").isNotNull();
        assertThat(registry.find(EsCapacityMetrics.INDEX_BYTES).gauge())
                .as("索引字节水位").isNotNull();
        assertThat(registry.find(EsCapacityMetrics.DISK_USED_PERCENT).gauge())
                .as("磁盘使用率水位").isNotNull();
    }
}
