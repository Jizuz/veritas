package com.veritas.mq;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * MQ lag 观测（design「任务 11」）：定时（30s）采样消费组积压量写 veritas_mq_lag
 * gauge；探测失败仅 ERROR 不中断（观测链路不阻断业务）。
 */
@Component
@ConditionalOnProperty("rocketmq.name-server")
public class MqLagSampler {

    private static final Logger log = LoggerFactory.getLogger(MqLagSampler.class);

    private final LagProbe probe;
    private final AtomicLong lag = new AtomicLong();

    public MqLagSampler(LagProbe probe, MeterRegistry registry) {
        this.probe = probe;
        Gauge.builder("veritas_mq_lag", lag, AtomicLong::doubleValue)
                .description("MQ 消费积压（broker offset - consumer offset 总和）")
                .register(registry);
    }

    /**
     * 定时采样（包内可见——单测直调）。
     */
    @Scheduled(fixedDelay = 30_000)
    void sample() {
        try {
            lag.set(probe.lag());
        } catch (Exception e) {
            log.error("MQ lag 采样失败（观测不阻断业务）：{}", e.getMessage());
        }
    }
}
