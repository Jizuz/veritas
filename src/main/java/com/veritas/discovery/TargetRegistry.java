package com.veritas.discovery;

import com.veritas.config.VeritasProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 目标注册表（design「包结构」discovery：服务发现订阅 + 静态目标合并 + hash 分片）。
 *
 * <p>每轮抓取调度前 refresh()：合并动态（Nacos）与静态清单（veritas.scrape.targets，
 * 格式 {@code app@host:port} 或 {@code host:port}，app 缺省取 host 段），按 instanceKey
 * 去重（静态优先），再按分片过滤出本实例负责的目标。
 */
public class TargetRegistry {

  private static final Logger log = LoggerFactory.getLogger(TargetRegistry.class);

  private final AppInstanceDiscoverer discoverer;
  private final VeritasProperties properties;
  private final ShardSelector shardSelector;
  private final VeritasClusterView clusterView;

  private volatile List<MetricTarget> current = List.of();

  public TargetRegistry(AppInstanceDiscoverer discoverer, VeritasProperties properties,
      ShardSelector shardSelector, VeritasClusterView clusterView) {
    this.discoverer = discoverer;
    this.properties = properties;
    this.shardSelector = shardSelector;
    this.clusterView = clusterView;
  }

  /** 刷新：合并动态 + 静态 + 去重 + 分片过滤，更新快照并返回本实例目标。 */
  public List<MetricTarget> refresh() {
    List<MetricTarget> dynamic = safe(discoverer.listInstances());
    List<MetricTarget> statik = parseStaticTargets(properties.getScrape().getTargets());
    List<MetricTarget> merged = merge(dynamic, statik);
    List<String> sortedInstances = clusterView.veritasInstanceKeys() == null
        ? List.of()
        : clusterView.veritasInstanceKeys().stream().sorted().toList();
    String selfKey = clusterView.selfKey();
    List<MetricTarget> mine = merged.stream()
        .filter(t -> shardSelector.isMine(t.instanceKey(), sortedInstances, selfKey))
        .toList();
    this.current = mine;
    log.debug("目标注册表刷新：动态 {} + 静态 {} → 合并 {}，本实例认领 {}",
        dynamic.size(), statik.size(), merged.size(), mine.size());
    return current;
  }

  /** 最近一次 refresh 的本实例目标（只读快照）。 */
  public List<MetricTarget> current() {
    return current;
  }

  /** 解析静态清单（非法条目跳过并告警——单条配置错误不影响整轮采集）。 */
  static List<MetricTarget> parseStaticTargets(List<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return List.of();
    }
    List<MetricTarget> result = new ArrayList<>();
    for (String entry : raw) {
      if (entry == null) {
        continue;
      }
      String trimmed = entry.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      String app = null;
      String hostPort = trimmed;
      int at = trimmed.indexOf('@');
      if (at > 0) {
        app = trimmed.substring(0, at);
        hostPort = trimmed.substring(at + 1);
      }
      int colon = hostPort.lastIndexOf(':');
      if (colon <= 0) {
        log.warn("跳过非法静态目标条目（缺 host/port 段）: {}", entry);
        continue;
      }
      String host = hostPort.substring(0, colon);
      String portStr = hostPort.substring(colon + 1);
      int port;
      try {
        port = Integer.parseInt(portStr);
      } catch (NumberFormatException e) {
        log.warn("跳过非法静态目标条目（端口非数字）: {}", entry);
        continue;
      }
      if (port < 1 || port > 65535) {
        log.warn("跳过非法静态目标条目（端口越界）: {}", entry);
        continue;
      }
      result.add(new MetricTarget(app != null ? app : host, host, port,
          MetricTarget.Source.STATIC));
    }
    return List.copyOf(result);
  }

  /** 合并去重：instanceKey 相同只保留一份，静态优先（人工配置意图强）。 */
  static List<MetricTarget> merge(List<MetricTarget> dynamic, List<MetricTarget> staticTargets) {
    LinkedHashMap<String, MetricTarget> byKey = new LinkedHashMap<>();
    for (MetricTarget t : safe(staticTargets)) {
      byKey.putIfAbsent(t.instanceKey(), t);
    }
    for (MetricTarget t : safe(dynamic)) {
      byKey.putIfAbsent(t.instanceKey(), t);
    }
    return List.copyOf(byKey.values());
  }

  private static List<MetricTarget> safe(List<MetricTarget> list) {
    return list == null ? List.of() : list;
  }
}
