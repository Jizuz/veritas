package com.veritas.discovery;

import com.alibaba.cloud.nacos.NacosServiceManager;
import com.alibaba.cloud.nacos.NacosDiscoveryProperties;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.ListView;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Nacos 动态目标发现（拉取式）：分页遍历服务列表 + 每服务取健康实例。
 *
 * <p>拉取时机 = 每轮抓取调度前由 TargetRegistry.refresh 调用（30s 周期满足
 * spec「自动发现 ≤ 2 分钟生效」）；发现源不可用时返回空列表，不中断刷新主循环。
 */
@Component
@ConditionalOnProperty(
    name = "spring.cloud.nacos.discovery.enabled",
    havingValue = "true")
public class NacosAppInstanceDiscoverer implements AppInstanceDiscoverer {

  private static final Logger log =
      LoggerFactory.getLogger(NacosAppInstanceDiscoverer.class);
  private static final int PAGE_SIZE = 100;

  private final NacosServiceManager serviceManager;
  private final NacosDiscoveryProperties discoveryProperties;

  public NacosAppInstanceDiscoverer(NacosServiceManager serviceManager,
      NacosDiscoveryProperties discoveryProperties) {
    this.serviceManager = serviceManager;
    this.discoveryProperties = discoveryProperties;
  }

  @Override
  public List<MetricTarget> listInstances() {
    try {
      NamingService naming = serviceManager.getNamingService();
      if (naming == null) {
        return List.of();
      }
      String group = discoveryProperties.getGroup();
      List<MetricTarget> result = new ArrayList<>();
      int pageNo = 1;
      while (true) {
        ListView<String> page = naming.getServicesOfServer(pageNo, PAGE_SIZE, group);
        if (page == null || page.getData() == null || page.getData().isEmpty()) {
          break;
        }
        for (String service : page.getData()) {
          naming.selectInstances(service, group, true).stream()
              .filter(inst -> inst.getIp() != null && inst.getPort() > 0)
              .map(inst -> new MetricTarget(service, inst.getIp(), inst.getPort(),
                  MetricTarget.Source.NACOS))
              .forEach(result::add);
        }
        if (page.getData().size() < PAGE_SIZE) {
          break; // 尾页
        }
        pageNo++;
      }
      return List.copyOf(result);
    } catch (Exception e) {
      // 发现源不可用不炸刷新主循环（spec：任何异常不中断调度），本轮按无动态目标处理
      log.warn("Nacos 服务发现查询失败，本轮按无动态目标处理: {}", e.getMessage());
      return List.of();
    }
  }
}
