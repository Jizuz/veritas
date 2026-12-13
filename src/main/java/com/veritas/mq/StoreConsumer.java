package com.veritas.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import io.micrometer.core.instrument.MeterRegistry;

import java.io.IOException;

import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 存储消费者（design「消费流程设计」）：顺序消费 delta Topic（同 series FIFO，
 * ShardingKey 由生产者拼装），逐条执行 StorePipeline 存储序列，链路成功才 ACK
 * （rocketmq-spring 语义：正常返回 = ACK，外抛异常 = NACK 重投）。
 *
 * <p>任一持久化环节失败不 ACK 由 MQ 重投；重试超限（reconsumeTimes ≥
 * veritas.mq.consumer-max-retries，默认 16）→ 转发死信 Topic veritas-metric-dlt +
 * veritas_mq_dlt_total 计数 + 吞掉异常返回成功（防顺序队列无限阻塞）。
 */
@Component
@ConditionalOnProperty("rocketmq.name-server")
@RocketMQMessageListener(
        topic = "${veritas.mq.topic-delta:veritas-metric-delta}",
        consumerGroup = "${veritas.mq.consumer-group:veritas-store-writer}",
        consumeMode = ConsumeMode.ORDERLY,
        consumeThreadNumber = 1)
public class StoreConsumer implements RocketMQListener<MessageExt> {

    private static final Logger log = LoggerFactory.getLogger(StoreConsumer.class);

    private final StorePipeline storePipeline;
    private final ObjectMapper objectMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final io.micrometer.core.instrument.Counter dltTotal;
    private final String topicDlt;
    private final int maxRetries;

    public StoreConsumer(VeritasProperties properties, StorePipeline storePipeline,
                         ObjectMapper objectMapper, RocketMQTemplate rocketMQTemplate,
                         MeterRegistry registry) {
        this.storePipeline = storePipeline;
        this.objectMapper = objectMapper;
        this.rocketMQTemplate = rocketMQTemplate;
        this.dltTotal = registry.counter("veritas_mq_dlt_total");
        this.topicDlt = properties.getMq().getTopicDlt();
        this.maxRetries = Math.max(1, properties.getMq().getConsumerMaxRetries());
    }

    @Override
    public void onMessage(MessageExt message) {
        try {
            ParsedSample sample = parse(message.getBody());
            storePipeline.process(sample);
            if (message.getReconsumeTimes() > 0) {
                log.info("重投消息消费成功（series={}, reconsumeTimes={}）",
                        MetricProducer.shardingKey(sample), message.getReconsumeTimes());
            }
        } catch (Exception e) {
            if (exceededMaxRetries(message.getReconsumeTimes())) {
                log.error("消费重试超限（reconsumeTimes={} ≥ {}），转死信 Topic {}：{}",
                        message.getReconsumeTimes(), maxRetries, topicDlt, e.getMessage());
                sendToDeadLetter(message);
                return;
            }
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("消费失败（NACK 重投）", e);
        }
    }

    /**
     * 解析消息体（包内可见——便于测试直接验证解析失败语义）。
     */
    ParsedSample parse(byte[] body) {
        try {
            return objectMapper.readValue(body, ParsedSample.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("消息体解析失败（毒消息）", e);
        }
    }

    /**
     * 是否已达重试上限（包内可见）。
     */
    boolean exceededMaxRetries(int reconsumeTimes) {
        return reconsumeTimes >= maxRetries;
    }

    /**
     * 转发死信（包内可见）。
     */
    void sendToDeadLetter(MessageExt message) {
        dltTotal.increment();
        try {
            rocketMQTemplate.syncSend(topicDlt, message.getBody());
        } catch (Exception e) {
            log.error("死信转发失败（MQ 整体故障，该消息计数后丢弃）：{}", e.getMessage());
        }
    }
}
