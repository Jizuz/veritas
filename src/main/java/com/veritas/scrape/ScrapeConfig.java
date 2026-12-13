package com.veritas.scrape;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.TargetRegistry;
import com.veritas.mq.MetricProducer;
import com.veritas.scrape.parser.MetricParser;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * scrape 装配（tasks.md 任务12）：解析器/抓取器/健康状态机/调度器整链接入容器；
 * MeterRegistry 由 actuator 提供；MetricProducer 无条件注入（MQ 缺席时 ObjectProvider
 * 返回 null，调度侧计数降级——spec「采集链不因 MQ 缺席崩溃」）。
 */
@Configuration
public class ScrapeConfig {

    @Bean
    public MetricParser metricParser(VeritasProperties properties) {
        return new MetricParser(properties);
    }

    @Bean
    public Scraper scraper(VeritasProperties properties, MetricParser parser,
                           MeterRegistry registry) {
        return new Scraper(properties, parser, registry);
    }

    @Bean
    public TargetHealth targetHealth(VeritasProperties properties, MeterRegistry registry) {
        return new TargetHealth(properties, registry);
    }

    @Bean
    public ScrapeScheduler scrapeScheduler(TargetRegistry targetRegistry, Scraper scraper,
                                           TargetHealth targetHealth, ObjectProvider<MetricProducer> producerProvider,
                                           VeritasProperties properties, MeterRegistry registry) {
        return new ScrapeScheduler(targetRegistry, scraper, targetHealth, producerProvider,
                properties, registry);
    }
}
