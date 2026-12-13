package com.veritas.store.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.compute.MetricSnapshot;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * SnapshotStore 的 Redis Hash 实现（`metrics:last:{app}:{instance}`，无 TTL）。
 *
 * <p>field=`{metric}|{labels_hash}`，value=JSON `{"v","ts"}`（design 定稿字段序）；
 * 单 field hSet 原子推进，序列一致性由 MQ 顺序消费（同 ShardingKey FIFO）保证。
 */
@Component
public class RedisSnapshotStore implements SnapshotStore {

  private final StringRedisTemplate template;
  private final ObjectMapper objectMapper;

  public RedisSnapshotStore(StringRedisTemplate template, ObjectMapper objectMapper) {
    this.template = template;
    this.objectMapper = objectMapper;
  }

  @Override
  public MetricSnapshot read(String app, String instance, String metric,
      String labelsHash) {
    Object raw = template.opsForHash().get(SnapshotStore.lastKey(app, instance),
        SnapshotStore.field(metric, labelsHash));
    if (raw == null) {
      return null;
    }
    try {
      JsonNode node = objectMapper.readTree(raw.toString());
      return new MetricSnapshot(node.get("ts").asLong(), node.get("v").asDouble());
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("快照 JSON 损坏: " + raw, e);
    }
  }

  @Override
  public void advance(String app, String instance, String metric, String labelsHash,
      MetricSnapshot snapshot) {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("v", snapshot.value());
    json.put("ts", snapshot.ts());
    try {
      template.opsForHash().put(SnapshotStore.lastKey(app, instance),
          SnapshotStore.field(metric, labelsHash), objectMapper.writeValueAsString(json));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("快照序列化失败: " + snapshot, e);
    }
  }
}

