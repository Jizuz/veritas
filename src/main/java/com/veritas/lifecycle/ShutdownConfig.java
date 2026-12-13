package com.veritas.lifecycle;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.ScrapeScheduler;
import com.veritas.store.EsBulkWriter;
import java.util.ArrayList;
import java.util.List;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * 优雅停机装配（任务 19，design「优雅停机」）：协调器为 SmartLifecycle 最高 phase bean，
 * Spring 停机时最先执行——停调度 → producer-flush(10s) → consumer-drain(30s) →
 * producer-close → es-bulk-flush（先于 ES client 关闭，保证 bulk 写队列排空落盘）→
 * es-client-close → redis-close。
 * 外部组件全走 ObjectProvider：test/无 MQ 环境对应步骤降级 no-op；
 * rocketmq-spring / Boot 销毁阶段的二次关闭由各组件幂等保证（container/producer/
 * LettuceConnectionFactory 均有运行标记）。
 */
@Configuration
public class ShutdownConfig {

    private static final Logger LOG = LoggerFactory.getLogger(ShutdownConfig.class);

    @Bean
    public GracefulShutdownCoordinator gracefulShutdownCoordinator(
            ScrapeScheduler scrapeScheduler,
            VeritasProperties properties,
            ObjectProvider<RocketMQTemplate> templateProvider,
            ObjectProvider<DefaultRocketMQListenerContainer> containerProvider,
            ObjectProvider<EsBulkWriter> esBulkWriterProvider,
            ObjectProvider<ElasticsearchClient> esClientProvider,
            ObjectProvider<RedisConnectionFactory> redisFactoryProvider) {
        VeritasProperties.Shutdown shutdown = properties.getShutdown();
        List<ShutdownStep> steps = new ArrayList<>();
        // ② 生产者 flush：syncSendOrderly 同步等待 broker ack（在途为空）——预留异步化扩展点
        steps.add(new ShutdownStep("producer-flush", () -> {
        }, shutdown.getProducerFlushTimeout()));
        // ③ 消费者排空：停 listener 容器（停止拉取 + 等当前消费完成；未 ACK 消息留 MQ 重放）
        steps.add(new ShutdownStep("consumer-drain", () ->
                containerProvider.forEach(container -> {
                    try {
                        container.stop();
                    } catch (Exception e) {
                        LOG.warn("停消费者容器失败（group={}）：{}", container.getConsumerGroup(),
                                e.getMessage());
                    }
                }), shutdown.getConsumerDrainTimeout()));
        // ④ 按序关闭：producer → ES bulk 队列排空 → ES client → Redis
        steps.add(new ShutdownStep("producer-close", () ->
                templateProvider.ifAvailable(template -> {
                    try {
                        template.destroy();
                    } catch (Exception e) {
                        LOG.warn("关 MQ producer 失败：{}", e.getMessage());
                    }
                }), shutdown.getCloseTimeout()));
        steps.add(new ShutdownStep("es-bulk-flush", () ->
                esBulkWriterProvider.ifAvailable(EsBulkWriter::close),
                shutdown.getCloseTimeout()));
        steps.add(new ShutdownStep("es-client-close", () ->
                esClientProvider.ifAvailable(client -> {
                    try {
                        client.shutdown();
                    } catch (Exception e) {
                        LOG.warn("关 ES client 失败：{}", e.getMessage());
                    }
                }), shutdown.getCloseTimeout()));
        steps.add(new ShutdownStep("redis-close", () ->
                redisFactoryProvider.ifAvailable(factory -> {
                    try {
                        if (factory instanceof DisposableBean disposable) {
                            disposable.destroy();
                        }
                    } catch (Exception e) {
                        LOG.warn("关 Redis 连接工厂失败：{}", e.getMessage());
                    }
                }), shutdown.getCloseTimeout()));
        return new GracefulShutdownCoordinator(scrapeScheduler, List.copyOf(steps));
    }
}