package com.veritas.discovery;

import com.alibaba.cloud.nacos.NacosServiceManager;
import com.alibaba.cloud.nacos.NacosDiscoveryProperties;
import com.alibaba.cloud.nacos.registry.NacosRegistration;
import com.alibaba.nacos.api.naming.NamingService;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * veritas 自身集群视角（Nacos 注册列表）：
 * selfKey = 本实例注册地址（ip:port）；实例列表 = 服务名对应健康实例。
 *
 * <p>Nacos 不可达时返回空列表 → 分片退化为全接管（漏采优先于停采，
 * 重复抓取由确定性 _id 与差值归零兜底，见 design 一致性 ③）。
 */
@Component
@ConditionalOnProperty(
    name = "spring.cloud.nacos.discovery.enabled",
    havingValue = "true")
public class NacosVeritasClusterView implements VeritasClusterView {

  private static final Logger log =
      LoggerFactory.getLogger(NacosVeritasClusterView.class);

  private final NacosServiceManager serviceManager;
  private final NacosDiscoveryProperties discoveryProperties;
  private final String selfKey;

  public NacosVeritasClusterView(NacosServiceManager serviceManager,
      NacosDiscoveryProperties discoveryProperties, NacosRegistration registration) {
    this.serviceManager = serviceManager;
    this.discoveryProperties = discoveryProperties;
    this.selfKey = registration.getHost() + ":" + registration.getPort();
  }

  @Override
  public String selfKey() {
    return selfKey;
  }

  @Override
  public List<String> veritasInstanceKeys() {
    try {
      NamingService naming = serviceManager.getNamingService();
      if (naming == null) {
        return List.of();
      }
      return naming.selectInstances(discoveryProperties.getService(),
          discoveryProperties.getGroup(), true).stream()
          .map(inst -> inst.getIp() + ":" + inst.getPort())
          .toList();
    } catch (Exception e) {
      log.warn("查询 veritas 实例列表失败，本轮按单实例全接管处理: {}", e.getMessage());
      return List.of();
    }
  }
}
