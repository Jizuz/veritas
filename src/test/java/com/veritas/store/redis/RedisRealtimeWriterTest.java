package com.veritas.store.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.OptionalDouble;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * RedisRealtimeWriter 单元测试（design「Redis缓存设计」实时层）：key 拼装、
 * TTL 2 分钟 set、read 命中/未命中。
 */
class RedisRealtimeWriterTest {

  private static final String RT_KEY = "metrics:rt:demo:tool_calls_total:h1";

  private final StringRedisTemplate template = mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
  private RedisRealtimeWriter writer;

  @BeforeEach
  void setUp() {
    when(template.opsForValue()).thenReturn(valueOps);
    writer = new RedisRealtimeWriter(template);
  }

  @Test
  @DisplayName("key 拼装：metrics:rt:{app}:{metric}:{labels_hash}")
  void keyAssembly() {
    assertThat(RealtimeWriter.key("demo", "tool_calls_total", "h1")).isEqualTo(RT_KEY);
  }

  @Test
  @DisplayName("refresh：set 最新值并带 2 分钟 TTL")
  void refreshSetsWithTwoMinuteTtl() {
    writer.refresh("demo", "tool_calls_total", "h1", 12.5);

    verify(valueOps).set(eq(RT_KEY), eq("12.5"), eq(Duration.ofMinutes(2)));
  }

  @Test
  @DisplayName("read 命中：返回实时层最新值")
  void readReturnsLatestValue() {
    when(valueOps.get(anyString())).thenReturn("12.5");

    OptionalDouble value = writer.read("demo", "tool_calls_total", "h1");

    assertThat(value).isPresent().hasValue(12.5);
  }

  @Test
  @DisplayName("read 未命中：返回 empty（实时层过期/未刷新）")
  void readEmptyWhenMissing() {
    when(valueOps.get(anyString())).thenReturn(null);

    assertThat(writer.read("demo", "tool_calls_total", "h1")).isEmpty();
  }
}
