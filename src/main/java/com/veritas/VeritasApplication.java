package com.veritas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * veritas——全链路埋点指标服务端（Nacos + SpringBoot，多实例）：
 * 发现抓取 /metrics → MQ 管道 → 增量计算 → ES/Redis 双写 → 聚合查询 API → 费用派生。
 * 启动即执行 fail-fast 自检（Nacos/ES/Redis/RocketMQ，见 StartupSelfCheck）。
 */
@SpringBootApplication
@EnableDiscoveryClient
@EnableScheduling
@ConfigurationPropertiesScan
public class VeritasApplication {

  public static void main(String[] args) {
    SpringApplication.run(VeritasApplication.class, args);
  }
}
