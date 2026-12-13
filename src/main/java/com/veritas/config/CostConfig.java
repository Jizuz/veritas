package com.veritas.config;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.exception.NacosException;
import com.veritas.compute.cost.CostDeriver;
import com.veritas.compute.cost.PriceTableProvider;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 费用派生装配（任务 13 接线）：单价表 Nacos 加载 + 消费内联派生。
 *
 * <p>ConfigService 仅在 Nacos 配置中心地址存在时创建（dev/prod）；test/本地环境缺席 →
 * PriceTableProvider 空表降级（单价缺失计数兜底，主流程无报错）。
 */
@Configuration
public class CostConfig {

    private static final Logger log = LoggerFactory.getLogger(CostConfig.class);

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty("spring.cloud.nacos.config.server-addr")
    public ConfigService nacosConfigService(
            @Value("${spring.cloud.nacos.config.server-addr}") String serverAddr)
            throws NacosException {
        Properties nacosProps = new Properties();
        nacosProps.setProperty("serverAddr", serverAddr);
        log.info("Nacos ConfigService 创建（单价表 dataId 动态加载）：{}", serverAddr);
        return NacosFactory.createConfigService(nacosProps);
    }

    @Bean
    public PriceTableProvider priceTableProvider(VeritasProperties properties,
                                                 ObjectProvider<ConfigService> configServiceProvider, MeterRegistry registry) {
        return new PriceTableProvider(properties, configServiceProvider, registry);
    }

    @Bean
    public CostDeriver costDeriver(VeritasProperties properties,
                                   PriceTableProvider priceTableProvider, MeterRegistry registry) {
        return new CostDeriver(properties, priceTableProvider, registry);
    }
}
