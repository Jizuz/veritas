package com.veritas.discovery;

import java.util.List;

/**
 * 被采集应用实例的动态发现源（Nacos 订阅的抽象，生产实现见 NacosAppInstanceDiscoverer）。
 *
 * <p>拉取式接口：每次抓取调度前由 TargetRegistry 调用合并（30s 周期即可满足
 * spec「自动发现 ≤ 2 分钟生效」时效，无需独立 push 通道）。
 */
public interface AppInstanceDiscoverer {

  /** 当前所有可采集的应用健康实例（服务注销后自动移出）。 */
  List<MetricTarget> listInstances();
}
