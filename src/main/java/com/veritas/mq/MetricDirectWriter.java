package com.veritas.mq;

import com.veritas.scrape.parser.ParsedSample;

/**
 * 本地直写服务（design「双路径降级」）：MQ 发送失败时，生产者进程内同步执行
 * 消费侧同款存储序列（读快照 → 差值 → bulk 写 ES → 刷新实时层 → 推进快照），
 * 兼容低吞吐的降级路径。
 *
 * <p>任务 10 由生产者经 ObjectProvider 注入（未接线时仅计数不静默丢数据）；
 * 任务 11 交付完整序列实现（与存储消费者共用差值/双写/快照组件）。
 */
public interface MetricDirectWriter {

  /**
   * 同步直写一条采样（fallback 路径，低吞吐可容忍；失败不外抛——由调用方计数观测）。
   *
   * @param sample 待直写的采样值
   */
  void writeDirect(ParsedSample sample);
}
