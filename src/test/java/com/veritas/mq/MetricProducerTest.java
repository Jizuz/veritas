package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.MessagingException;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.spring.core.RocketMQTemplate;

/**
 * MetricProducer 单元测试（design「异步流程设计」双路径）：
 * ShardingKey 拼装、顺序消息 payload、发送失败 fallback + 计数、恢复逐轮回切。
 */
class MetricProducerTest {

  private static final String TOPIC = "veritas-metric-delta";
  private static final String SHARDING_KEY = "demo|10.0.0.1:8080|tool_calls_total|h1";
  private static final ParsedSample SAMPLE = new ParsedSample(
      "demo", "10.0.0.1:8080", 1_740_000_000_000L, "tool_calls_total",
      Map.of("model", "gpt-4"), 12.5, SampleKind.COUNTER, "h1");

  private final RocketMQTemplate template = mock(RocketMQTemplate.class);
  private final MetricDirectWriter directWriter = mock(MetricDirectWriter.class);
  @SuppressWarnings("unchecked")
  private final ObjectProvider<MetricDirectWriter> provider =
      mock(ObjectProvider.class);
  private final MeterRegistry registry = new SimpleMeterRegistry();
  private MetricProducer producer;

  @BeforeEach
  void setUp() {
    when(provider.getIfAvailable()).thenReturn(directWriter);
    producer = new MetricProducer(template, new ObjectMapper(), registry, provider, TOPIC);
  }

  @Test
  @DisplayName("ShardingKey 拼装：{app}|{instance}|{metric}|{labels_hash}")
  void shardingKeyAssembly() {
    assertThat(MetricProducer.shardingKey(SAMPLE)).isEqualTo(SHARDING_KEY);
  }

  @Test
  @DisplayName("send 成功：顺序消息 syncSendOrderly，payload 为采样值全字段 JSON")
  void sendSuccessUsesOrderlyWithFullPayload() throws Exception {
    producer.send(SAMPLE);

    ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
    verify(template).syncSendOrderly(eq(TOPIC), payloadCaptor.capture(),
        eq(SHARDING_KEY));
    JsonNode node = new ObjectMapper().readTree(payloadCaptor.getValue().toString());
    assertThat(node.get("app").asText()).isEqualTo("demo");
    assertThat(node.get("instance").asText()).isEqualTo("10.0.0.1:8080");
    assertThat(node.get("metric").asText()).isEqualTo("tool_calls_total");
    assertThat(node.get("labelsHash").asText()).isEqualTo("h1");
    assertThat(node.get("value").asDouble()).isEqualTo(12.5);
    assertThat(node.get("ts").asLong()).isEqualTo(1_740_000_000_000L);
    assertThat(node.get("kind").asText()).isEqualTo("COUNTER");
    verify(directWriter, times(0)).writeDirect(any());
  }

  @Test
  @DisplayName("send 失败：回退直写被调 + veritas_mq_fallback_total/send_failures 计数各 1")
  void sendFailureFallsBackToDirectWriteWithCounters() {
    when(template.syncSendOrderly(anyString(), any(Object.class), anyString()))
        .thenThrow(new MessagingException("mq cluster down"));

    producer.send(SAMPLE);

    verify(directWriter).writeDirect(SAMPLE);
    assertThat(registry.counter("veritas_mq_fallback_total").count()).isEqualTo(1.0);
    assertThat(registry.counter("veritas_mq_send_failures_total").count()).isEqualTo(1.0);
  }

  @Test
  @DisplayName("恢复回切：失败一次成功一次 → 第二条走 MQ，直写仅 1 次")
  void recoversBackToMqAfterTransientFailure() {
    when(template.syncSendOrderly(anyString(), any(Object.class), anyString()))
        .thenThrow(new MessagingException("timeout"))
        .thenReturn(null);

    producer.send(SAMPLE);
    producer.send(SAMPLE);

    verify(template, times(2)).syncSendOrderly(anyString(), any(Object.class),
        anyString());
    verify(directWriter, times(1)).writeDirect(SAMPLE);
  }
}
