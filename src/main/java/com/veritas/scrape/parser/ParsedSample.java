package com.veritas.scrape.parser;

import java.util.Map;

/**
 * 解析产物：单条采样值（MQ 消息体，消费侧差值计算输入）。
 *
 * @param app 应用名（目标 app）
 * @param instance 实例标识（host:port）
 * @param ts 采集时间戳（毫秒）
 * @param metric 指标名（含 histogram/summary 拆分后的 _count/_sum 后缀）
 * @param labels 白名单过滤后的 label（不可变）
 * @param value 采样值
 * @param kind 类型
 * @param labelsHash label 有序拼接哈希（幂等键成分）
 */
public record ParsedSample(
    String app,
    String instance,
    long ts,
    String metric,
    Map<String, String> labels,
    double value,
    SampleKind kind,
    String labelsHash) {

  public ParsedSample {
    labels = labels == null ? Map.of() : Map.copyOf(labels);
  }
}
