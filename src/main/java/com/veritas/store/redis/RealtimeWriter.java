package com.veritas.store.redis;

import java.util.OptionalDouble;

/**
 * 实时层（design「Redis缓存设计」`metrics:rt:{app}:{metric}:{labels_hash}`）：String
 * 最新值，TTL 2 分钟——实时页秒级读（gauge 类为主）。
 *
 * <p>刷新失败仅影响实时页（可容忍，下轮覆盖，不阻断消费 ACK）。
 */
public interface RealtimeWriter {

  /** String key：`metrics:rt:{app}:{metric}:{labels_hash}`。 */
  static String key(String app, String metric, String labelsHash) {
    return "metrics:rt:" + app + ":" + metric + ":" + labelsHash;
  }

  /** 刷新最新值（带 2 分钟 TTL；消费序列中写 ES 成功后调用）。 */
  void refresh(String app, String metric, String labelsHash, double value);

  /** 读取最新值（查询 API realtime 直读入口；缺失返回 empty）。 */
  OptionalDouble read(String app, String metric, String labelsHash);
}
