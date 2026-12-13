package com.veritas.scrape.parser;

/**
 * 采样类型（design ES 文档 kind 的采集侧来源；消费侧 counter → counter_delta）。
 */
public enum SampleKind {
  COUNTER,
  GAUGE,
  HISTOGRAM_COUNT,
  HISTOGRAM_SUM
}
