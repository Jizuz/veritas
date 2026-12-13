package com.veritas.discovery;

import java.net.URI;

/**
 * 抓取目标（design「包结构」discovery：动态 + 静态合并的最小单元）。
 *
 * <p>分片 key = app + instance（design「一致性」分片防重），静态目标与 Nacos 发现目标统一形态。
 */
public record MetricTarget(String app, String host, int port, Source source) {

  /** 目标来源：服务发现动态注册 / 静态清单配置。 */
  public enum Source {
    NACOS,
    STATIC
  }

  /** 分片与去重键：app|host:port（同 key 双来源只保留一份）。 */
  public String instanceKey() {
    return app + "|" + host + ":" + port;
  }

  /** 抓取地址：内网明文 /metrics 端点。 */
  public URI scrapeUri() {
    return URI.create("http://" + host + ":" + port + "/metrics");
  }
}
