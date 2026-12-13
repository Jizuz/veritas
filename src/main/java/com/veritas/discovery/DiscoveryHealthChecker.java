package com.veritas.discovery;

import com.alibaba.cloud.nacos.NacosServiceManager;
import com.veritas.common.ComponentChecker;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Nacos 注册就绪检查：发现数据源不可用则拒绝启动（抓取任务依赖服务发现）。
 * getNamingService() 非空（注册完成）+ 查询一次服务列表验证 server 连通。
 */
@Component
@ConditionalOnProperty(
    name = "spring.cloud.nacos.discovery.enabled",
    havingValue = "true",
    matchIfMissing = true)
@Order(1)
public class DiscoveryHealthChecker implements ComponentChecker {

  private static final Logger log = LoggerFactory.getLogger(DiscoveryHealthChecker.class);

  private final NacosServiceManager serviceManager;

  public DiscoveryHealthChecker(NacosServiceManager serviceManager) {
    this.serviceManager = serviceManager;
  }

  @Override
  public String name() {
    return "nacos";
  }

  @Override
  public void check() throws Exception {
    if (serviceManager.getNamingService() == null) {
      throw new IOException("Nacos discovery 未就绪（NamingService 未初始化，注册失败）");
    }
    // 轻量 server 交互：查询服务列表（连接失败抛 NacosException → fail-fast）
    serviceManager.getNamingService().getServicesOfServer(1, 1, "");
    log.info("Nacos discovery ready, registry reachable");
  }
}
