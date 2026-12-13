package com.veritas.store.redis;

import java.time.Duration;
import java.util.OptionalDouble;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * RealtimeWriter 的 Redis String 实现（`metrics:rt:{app}:{metric}:{labels_hash}`，
 * TTL 2 分钟）。
 *
 * <p>刷新失败仅影响实时页（可容忍，下轮覆盖，不阻断消费 ACK）——异常由调用方
 * （存储消费者）按该语义捕获降级。
 */
@Component
public class RedisRealtimeWriter implements RealtimeWriter {

  /** design 定稿：实时层 TTL 2 分钟（下轮采集周期 30s 内多次覆盖，过期兜底）。 */
  static final Duration REALTIME_TTL = Duration.ofMinutes(2);

  private final StringRedisTemplate template;

  public RedisRealtimeWriter(StringRedisTemplate template) {
    this.template = template;
  }

  @Override
  public void refresh(String app, String metric, String labelsHash, double value) {
    template.opsForValue().set(RealtimeWriter.key(app, metric, labelsHash),
        Double.toString(value), REALTIME_TTL);
  }

  @Override
  public OptionalDouble read(String app, String metric, String labelsHash) {
    String raw = template.opsForValue().get(RealtimeWriter.key(app, metric, labelsHash));
    if (raw == null) {
      return OptionalDouble.empty();
    }
    return OptionalDouble.of(Double.parseDouble(raw));
  }
}

