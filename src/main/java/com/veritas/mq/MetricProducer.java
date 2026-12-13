package com.veritas.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.scrape.parser.ParsedSample;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * MQ 生产者（design「异步流程设计」双路径）：顺序消息 syncSendOrderly 投递采样值，
 * ShardingKey = {app}|{instance}|{metric}|{labels_hash}（同 series FIFO 保差值链）。
 *
 * <p>发送失败 → 回退同步直写（ObjectProvider 注入任务 11 的直写序列）+
 * veritas_mq_send_failures_total / veritas_mq_fallback_total 计数 + WARN；
 * MQ 恢复后按发送结果逐轮判定自动切回（每条独立尝试，无人工干预）。
 */
@Component
@ConditionalOnProperty("rocketmq.name-server")
public class MetricProducer {

    private static final Logger log = LoggerFactory.getLogger(MetricProducer.class);

    private final RocketMQTemplate template;
    private final ObjectMapper objectMapper;
    private final MeterRegistry registry;
    private final ObjectProvider<MetricDirectWriter> directWriterProvider;
    private final String topicDelta;

    public MetricProducer(
            RocketMQTemplate template,
            ObjectMapper objectMapper,
            MeterRegistry registry,
            ObjectProvider<MetricDirectWriter> directWriterProvider,
            @Value("${veritas.mq.topic-delta:veritas-metric-delta}") String topicDelta) {
        this.template = template;
        this.objectMapper = objectMapper;
        this.registry = registry;
        this.directWriterProvider = directWriterProvider;
        this.topicDelta = topicDelta;
    }

    /**
     * 顺序消息 ShardingKey：{app}|{instance}|{metric}|{labels_hash}。
     */
    public static String shardingKey(ParsedSample sample) {
        return sample.app() + "|" + sample.instance() + "|" + sample.metric() + "|"
                + sample.labelsHash();
    }

    /**
     * 投递一条采样（消息体 = 采样值 JSON；失败回退直写双路径）。
     */
    public void send(ParsedSample sample) {
        String shardingKey = shardingKey(sample);
        try {
            String payload = objectMapper.writeValueAsString(sample);
            template.syncSendOrderly(topicDelta, payload, shardingKey);
        } catch (Exception e) {
            if (registry != null) {
                registry.counter("veritas_mq_send_failures_total").increment();
                registry.counter("veritas_mq_fallback_total").increment();
            }
            log.warn("MQ 发送失败，回退同步直写: shardingKey={}, reason={}",
                    shardingKey, e.getMessage());
            MetricDirectWriter directWriter = directWriterProvider.getIfAvailable();
            if (directWriter == null) {
                log.error("直写服务未接线（任务 11 前降级窗口），fallback 采样仅计数丢弃: {}",
                        shardingKey);
                return;
            }
            directWriter.writeDirect(sample);
        }
    }
}
