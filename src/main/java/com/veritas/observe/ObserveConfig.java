package com.veritas.observe;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.cluster.ClusterStatsResponse;
import co.elastic.clients.elasticsearch.cluster.stats.ClusterFileSystem;
import com.veritas.discovery.DiscoveryHealthChecker;
import com.veritas.mq.MqBootstrap;
import com.veritas.query.QueryCache;
import com.veritas.store.RedisBootstrap;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 自举观测装配（任务 18）：
 *
 * <ul>
 *   <li>查询防护链指标（拒绝计数 + 缓存命中）；
 *   <li>ES 容量水位（周期采样 60s，daemon 线程，关闭时销毁）；
 *   <li>组件探针（ES/Redis/RocketMQ/Nacos → readiness 组；liveness 仅进程存活态）。
 * </ul>
 *
 * <p>readiness/liveness 分组由 application.yml management.endpoint.health.group
 * 声明；test profile 下 RocketMQ/Nacos 探针不装配（依赖 bean 条件缺失，组成员容忍）。
 */
@Configuration
public class ObserveConfig {

    /**
     * 容量水位采样周期（对齐大盘 60s 轮询）。
     */
    private static final Duration CAPACITY_SAMPLE_INTERVAL = Duration.ofSeconds(60);

    @Bean
    public QueryMetrics queryMetrics(MeterRegistry registry, QueryCache queryCache) {
        QueryMetrics metrics = new QueryMetrics(registry);
        metrics.bindCache(queryCache);
        return metrics;
    }

    /**
     * ES 容量水位（cluster.stats 一次请求取三值；读取失败保留旧值/NaN=未知）。
     */
    @Bean(destroyMethod = "close")
    public EsCapacityMetrics esCapacityMetrics(
            MeterRegistry registry, ElasticsearchClient client) {
        return new EsCapacityMetrics(registry, () -> {
            ClusterStatsResponse stats = client.cluster().stats();
            ClusterFileSystem fs = stats.nodes().fs();
            long total = fs.totalInBytes();
            long available = fs.availableInBytes();
            double diskUsedPercent =
                    total <= 0 ? Double.NaN : (total - available) * 100.0 / total;
            return new EsCapacityMetrics.Snapshot(
                    stats.indices().docs().count(),
                    stats.indices().store().sizeInBytes(),
                    diskUsedPercent);
        }, CAPACITY_SAMPLE_INTERVAL);
    }

    @Bean
    public ComponentHealthIndicator esStore(ElasticsearchClient client) {
        return new ComponentHealthIndicator("esStore",
                () -> Boolean.TRUE.equals(client.ping().value()));
    }

    @Bean
    public ComponentHealthIndicator redis(RedisBootstrap redisBootstrap) {
        return new ComponentHealthIndicator("redis", () -> {
            redisBootstrap.check();
            return null;
        });
    }

    @Bean
    // 属性条件镜像 MqBootstrap（其顺序无关的判定依据），避免 @ConditionalOnBean 的
    // 配置类评估顺序敏感（jar 物理类序反转时 rocketmq bean 会先于 MqBootstrap 条件评估）。
    @ConditionalOnProperty(
        prefix = "rocketmq",
        name = {"name-server", "producer.group"})
    public ComponentHealthIndicator rocketmq(MqBootstrap mqBootstrap) {
        return new ComponentHealthIndicator("rocketmq", () -> {
            mqBootstrap.check();
            return null;
        });
    }

    @Bean
    // 同理换属性条件：与 DiscoveryHealthChecker 的装配条件完全镜像（顺序无关）。
    @ConditionalOnProperty(
        name = "spring.cloud.nacos.discovery.enabled",
        havingValue = "true",
        matchIfMissing = true)
    public ComponentHealthIndicator nacos(DiscoveryHealthChecker discoveryHealthChecker) {
        return new ComponentHealthIndicator("nacos", () -> {
            discoveryHealthChecker.check();
            return null;
        });
    }
}
