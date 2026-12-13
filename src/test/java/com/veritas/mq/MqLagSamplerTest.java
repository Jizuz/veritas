package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MqLagSampler 单元测试（design「MQ lag 观测」）：probe → veritas_mq_lag gauge；
 * 探测失败仅记录不外抛（观测不阻断业务）。
 */
class MqLagSamplerTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    @DisplayName("采样成功：lag 值写入 veritas_mq_lag gauge")
    void sampleUpdatesLagGauge() {
        MqLagSampler sampler = new MqLagSampler(() -> 42L, registry);

        sampler.sample();

        assertThat(registry.get("veritas_mq_lag").gauge().value()).isEqualTo(42.0);
    }

    @Test
    @DisplayName("探测失败：不外抛（下次采样继续重试）")
    void probeFailureIsSwallowed() {
        MqLagSampler sampler = new MqLagProbeFailureFixture();

        assertThatCode(sampler::sample).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("连续采样覆盖：gauge 始终反映最新值")
    void repeatedSamplesOverwriteGauge() {
        MqLagSampler sampler = new MqLagSampler(() -> 7L, registry);

        sampler.sample();
        sampler.sample();

        assertThat(registry.get("veritas_mq_lag").gauge().value()).isEqualTo(7.0);
    }

    /**
     * 探测恒失败夹具（IllegalStateException）。
     */
    private final class MqLagProbeFailureFixture extends MqLagSampler {

        private MqLagProbeFailureFixture() {
            super(() -> {
                throw new IllegalStateException("namesrv 不可达");
            }, registry);
        }
    }
}
