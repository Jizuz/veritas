package com.veritas.query;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.observe.QueryMetrics;
import com.veritas.config.SentinelGuard;
import com.veritas.config.SentinelRules;
import com.veritas.config.StaticTokenVerifier;
import com.veritas.config.TokenVerifier;
import com.veritas.config.VeritasProperties;
import com.veritas.store.redis.RealtimeWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 查询侧装配（任务 14/15/16/17）：聚合查询 + 序列查询 + 事件明细检索 +
 * 防护链（Sentinel 限流熔断 + Caffeine 缓存）。ElasticsearchClient 由 Boot
 * 自动配置提供；RealtimeWriter 由 @Component 装配；鉴权拦截器见 WebConfig。
 */
@Configuration
public class QueryConfig {

    @Bean
    public SentinelGuard sentinelGuard(VeritasProperties properties) {
        // 防护链规则注册（Flow×3 + Degrade×2 + System，全量覆盖幂等）
        SentinelRules.register(properties.getQuery());
        return new SentinelGuard();
    }

    @Bean
    public QueryCache queryCache(VeritasProperties properties) {
        VeritasProperties.Cache cache = properties.getQuery().getCache();
        if (!cache.isEnabled()) {
            return QueryCache.disabled();
        }
        return new QueryCache(cache.getMaximumSize(), cache.getExpireAfterWrite());
    }

    /**
     * 鉴权校验器（独立 bean——OIDC 就绪后替换实现类即可，拦截器零改动）。
     */
    @Bean
    public TokenVerifier tokenVerifier(VeritasProperties properties) {
        return new StaticTokenVerifier(properties);
    }

    @Bean
    public MetricQueryService metricQueryService(
            ElasticsearchClient client, RealtimeWriter realtimeWriter,
            VeritasProperties properties, QueryCache queryCache, SentinelGuard guard,
            QueryMetrics queryMetrics) {
        return new MetricQueryService(client, realtimeWriter, properties, queryCache,
                guard, queryMetrics);
    }

    @Bean
    public MetricQueryController metricQueryController(MetricQueryService service) {
        return new MetricQueryController(service);
    }

    @Bean
    public MetricSeriesService metricSeriesService(
            ElasticsearchClient client, VeritasProperties properties,
            QueryCache queryCache, SentinelGuard guard,
            QueryMetrics queryMetrics) {
        return new MetricSeriesService(client, properties, queryCache, guard, queryMetrics);
    }

    @Bean
    public MetricSeriesController metricSeriesController(MetricSeriesService service) {
        return new MetricSeriesController(service);
    }

    @Bean
    public EventSearchService eventSearchService(ElasticsearchClient client) {
        return new EventSearchService(client);
    }

    @Bean
    public EventSearchController eventSearchController(EventSearchService service) {
        return new EventSearchController(service);
    }
}
