package com.veritas.scrape.parser;

import java.util.List;

/**
 * 解析结果：样本集合 + 丢弃计数（自举指标输入，design「label 白名单校验」veritas_labels_dropped_total）。
 *
 * @param samples 白名单过滤后的样本
 * @param droppedFamilies 缺 HELP/TYPE 或类型不支持的 family 丢弃数
 * @param droppedLabels 黑名单命中丢弃的 label 数
 */
public record ParseResult(List<ParsedSample> samples, int droppedFamilies, int droppedLabels) {

  public ParseResult {
    samples = samples == null ? List.of() : List.copyOf(samples);
  }
}
