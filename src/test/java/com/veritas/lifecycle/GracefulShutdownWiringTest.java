package com.veritas.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.ScrapeScheduler;
import com.veritas.store.EsBulkWriter;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.context.scope.refresh.RefreshScope;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * 停机装配（任务 19 红阶段）：
 * 步骤序列与 design「优雅停机」顺序一致；MQ/ES/Redis 组件缺席时降级（对应步骤 no-op 不抛）。
 */
class GracefulShutdownWiringTest {

    @Test
    @DisplayName("装配的停机步骤序列与 design 停机顺序一致")
    void wiredStepsMatchDesignedShutdownOrder() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            registerExternalComponentMocks(ctx);
            ctx.register(ShutdownConfig.class);
            ctx.refresh();

            GracefulShutdownCoordinator coordinator = ctx.getBean(GracefulShutdownCoordinator.class);

            assertThat(coordinator.steps())
                    .extracting(ShutdownStep::name)
                    .containsExactly("producer-flush", "consumer-drain", "producer-close",
                            "es-bulk-flush", "es-client-close", "redis-close");
        }
    }

    @Test
    @DisplayName("MQ/ES/Redis 组件缺席时降级装配，停机序列可完整执行不抛")
    void degradesGracefullyWhenExternalComponentsAbsent() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getBeanFactory().registerScope("refresh", new RefreshScope());
            ctx.registerBean(ScrapeScheduler.class, () -> mock(ScrapeScheduler.class));
            ctx.registerBean(VeritasProperties.class, VeritasProperties::new);
            ctx.register(ShutdownConfig.class);
            ctx.refresh();

            GracefulShutdownCoordinator coordinator = ctx.getBean(GracefulShutdownCoordinator.class);

            assertThatCode(() -> {
                coordinator.start();
                coordinator.stop();
            }).doesNotThrowAnyException();
        }
    }

    private void registerExternalComponentMocks(AnnotationConfigApplicationContext ctx) {
        // VeritasProperties 带 @RefreshScope——裸上下文需注册 refresh scope 才能实例化
        ctx.getBeanFactory().registerScope("refresh", new RefreshScope());
        ctx.registerBean(ScrapeScheduler.class, () -> mock(ScrapeScheduler.class));
        ctx.registerBean(VeritasProperties.class, VeritasProperties::new);
        ctx.registerBean(RocketMQTemplate.class, () -> mock(RocketMQTemplate.class));
        ctx.registerBean(DefaultRocketMQListenerContainer.class,
                () -> mock(DefaultRocketMQListenerContainer.class));
        ctx.registerBean(EsBulkWriter.class, () -> mock(EsBulkWriter.class));
        ctx.registerBean(ElasticsearchClient.class, () -> mock(ElasticsearchClient.class));
        ctx.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
    }
}