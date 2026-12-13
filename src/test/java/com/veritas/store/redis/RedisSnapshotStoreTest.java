package com.veritas.store.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.compute.MetricSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * RedisSnapshotStore 单元测试（design「Redis缓存设计」快照层）：key/field 拼装、
 * JSON `{v,ts}` 解析、首采 null、损坏 JSON 显式失败、advance 写入内容。
 */
class RedisSnapshotStoreTest {

  private static final String LAST_KEY = "metrics:last:demo:10.0.0.1:8080";
  private static final String FIELD = "tool_calls_total|h1";
  private static final long TS = 1_740_000_000_000L;

  private final StringRedisTemplate template = mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked")
  private final HashOperations<String, Object, Object> hashOps =
      mock(HashOperations.class);
  private RedisSnapshotStore store;

  @BeforeEach
  void setUp() {
    when(template.opsForHash()).thenReturn(hashOps);
    store = new RedisSnapshotStore(template, new ObjectMapper());
  }

  @Test
  @DisplayName("key/field 拼装：metrics:last:{app}:{instance} 与 {metric}|{labels_hash}")
  void keyAndFieldAssembly() {
    assertThat(SnapshotStore.lastKey("demo", "10.0.0.1:8080")).isEqualTo(LAST_KEY);
    assertThat(SnapshotStore.field("tool_calls_total", "h1")).isEqualTo(FIELD);
  }

  @Test
  @DisplayName("read 解析 JSON 快照：{v, ts} → MetricSnapshot")
  void readParsesSnapshotJson() {
    when(hashOps.get(LAST_KEY, FIELD)).thenReturn("{\"v\":12.5,\"ts\":1740000000000}");

    MetricSnapshot snapshot = store.read("demo", "10.0.0.1:8080",
        "tool_calls_total", "h1");

    assertThat(snapshot).isEqualTo(new MetricSnapshot(1_740_000_000_000L, 12.5));
    verify(hashOps).get(LAST_KEY, FIELD);
  }

  @Test
  @DisplayName("read 首采：无快照返回 null（DeltaCalculator 判定首采分支）")
  void readReturnsNullForFirstSample() {
    when(hashOps.get(LAST_KEY, FIELD)).thenReturn(null);

    assertThat(store.read("demo", "10.0.0.1:8080", "tool_calls_total", "h1")).isNull();
  }

  @Test
  @DisplayName("read 损坏 JSON：显式失败（IllegalStateException），不静默当首采")
  void readFailsOnCorruptedJson() {
    when(hashOps.get(LAST_KEY, FIELD)).thenReturn("{not-json");

    assertThatThrownBy(() -> store.read("demo", "10.0.0.1:8080",
        "tool_calls_total", "h1")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("advance 写入：Hash put 到 lastKey/field，值含 v 与 ts")
  void advanceWritesVAndTsJson() throws Exception {
    store.advance("demo", "10.0.0.1:8080", "tool_calls_total", "h1",
        new MetricSnapshot(TS, 12.5));

    ArgumentCaptor<Object> valueCaptor = ArgumentCaptor.forClass(Object.class);
    verify(hashOps).put(org.mockito.ArgumentMatchers.eq(LAST_KEY),
        org.mockito.ArgumentMatchers.eq(FIELD), valueCaptor.capture());
    com.fasterxml.jackson.databind.JsonNode node =
        new ObjectMapper().readTree(valueCaptor.getValue().toString());
    assertThat(node.get("v").asDouble()).isEqualTo(12.5);
    assertThat(node.get("ts").asLong()).isEqualTo(TS);
  }
}
