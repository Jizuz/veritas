package com.veritas.discovery;

import com.veritas.config.VeritasProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * discovery 装配（design「包结构」）：
 * Nacos 开（dev/prod）→ NacosAppInstanceDiscoverer + NacosVeritasClusterView；
 * Nacos 关（test/基线显式 enabled=false 或缺失）→ Noop + Standalone（全接管单机语义）。
 * TargetRegistry / ShardSelector 恒装配。
 */
@Configuration
public class DiscoveryConfig {

  @Bean
  public ShardSelector shardSelector() {
    return new ShardSelector();
  }

  @Bean
  public TargetRegistry targetRegistry(AppInstanceDiscoverer discoverer,
      VeritasProperties properties, ShardSelector shardSelector,
      VeritasClusterView clusterView) {
    return new TargetRegistry(discoverer, properties, shardSelector, clusterView);
  }

  @Bean
  @ConditionalOnProperty(
      name = "spring.cloud.nacos.discovery.enabled",
      havingValue = "false",
      matchIfMissing = true)
  public AppInstanceDiscoverer noopAppInstanceDiscoverer() {
    return new NoopAppInstanceDiscoverer();
  }

  @Bean
  @ConditionalOnProperty(
      name = "spring.cloud.nacos.discovery.enabled",
      havingValue = "false",
      matchIfMissing = true)
  public VeritasClusterView standaloneClusterView() {
    return new StandaloneClusterView();
  }
}
