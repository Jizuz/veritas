package com.veritas.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * EsBulkWriter 单元测试（design「存储设计」写侧）：_id 确定性（同输入同 id、
 * labels 字段序无关）、双阈值 flush、批内容组装（按日索引/幂等 id/文档字段）、
 * 失败重试 1 次进死信语义、背压回调、优雅停机 flush 残余。
 */
class EsBulkWriterTest {

  private static final long TS = 1_740_000_000_000L;

  private final ElasticsearchClient client = mock(ElasticsearchClient.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private VeritasProperties properties;
  private EsBulkWriter writer;

  @BeforeEach
  void setUp() throws Exception {
    properties = new VeritasProperties();
    BulkResponse ok = mock(BulkResponse.class);
    when(ok.errors()).thenReturn(false);
    when(client.bulk(any(BulkRequest.class))).thenReturn(ok);
  }

  @AfterEach
  void tearDown() {
    if (writer != null) {
      writer.close();
    }
  }

  private EsBulkWriter newWriter(int maxActions, Duration interval, int capacity) {
    properties.getStore().setQueueCapacity(capacity);
    properties.getStore().getBulk().setMaxActions(maxActions);
    properties.getStore().getBulk().setFlushInterval(interval);
    writer = new EsBulkWriter(properties, client, registry);
    return writer;
  }

  private ParsedSample sample(SampleKind kind, double value, String labelsHash) {
    LinkedHashMap<String, String> labels = new LinkedHashMap<>();
    labels.put("tool", "search");
    labels.put("provider", "openai");
    return new ParsedSample("demo", "10.0.0.1:8080", TS, "tool_calls_total",
        labels, value, kind, labelsHash);
  }

  @Test
  @DisplayName("docId 确定性：同输入同 id，64 位小写 hex")
  void docIdStableAndHex() {
    String first = EsBulkWriter.docId(TS, "demo", "10.0.0.1:8080",
        "tool_calls_total", "hash-1", "counter_delta");
    String second = EsBulkWriter.docId(TS, "demo", "10.0.0.1:8080",
        "tool_calls_total", "hash-1", "counter_delta");
    assertThat(first).isEqualTo(second).matches("[0-9a-f]{64}");
  }

  @Test
  @DisplayName("labels 字段序无关：同 series（labels_hash 相同）产出相同 _id")
  void sameSeriesDifferentLabelOrderSharesDocId() throws Exception {
    newWriter(2, Duration.ofSeconds(60), 100);
    LinkedHashMap<String, String> first = new LinkedHashMap<>();
    first.put("tool", "search");
    first.put("provider", "openai");
    LinkedHashMap<String, String> second = new LinkedHashMap<>();
    second.put("provider", "openai");
    second.put("tool", "search");
    writer.offer(new ParsedSample("demo", "10.0.0.1:8080", TS, "tool_calls_total",
        first, 1.0, SampleKind.GAUGE, "hash-1"), 1.0);
    writer.offer(new ParsedSample("demo", "10.0.0.1:8080", TS, "tool_calls_total",
        second, 2.0, SampleKind.GAUGE, "hash-1"), 2.0);

    ArgumentCaptor<BulkRequest> captor = ArgumentCaptor.forClass(BulkRequest.class);
    verify(client, timeout(5000)).bulk(captor.capture());
    BulkRequest request = captor.getValue();
    assertThat(request.operations()).hasSize(2);
    assertThat(request.operations().get(0).index().id())
        .isEqualTo(request.operations().get(1).index().id());
  }

  @Test
  @DisplayName("kind 进幂等键并映射文档值：COUNTER→counter_delta / GAUGE→gauge")
  void kindMapsAndDistinguishesDocId() throws Exception {
    newWriter(2, Duration.ofSeconds(60), 100);
    writer.offer(sample(SampleKind.COUNTER, 10.0, "hash-1"), 10.0);
    writer.offer(sample(SampleKind.GAUGE, 3.0, "hash-1"), 3.0);

    ArgumentCaptor<BulkRequest> captor = ArgumentCaptor.forClass(BulkRequest.class);
    verify(client, timeout(5000)).bulk(captor.capture());
    BulkRequest request = captor.getValue();
    assertThat(request.operations().get(0).index().id())
        .isNotEqualTo(request.operations().get(1).index().id());
    @SuppressWarnings("unchecked")
    Map<String, Object> firstDoc =
        (Map<String, Object>) request.operations().get(0).index().document();
    @SuppressWarnings("unchecked")
    Map<String, Object> secondDoc =
        (Map<String, Object>) request.operations().get(1).index().document();
    assertThat(firstDoc).containsEntry("kind", "counter_delta");
    assertThat(secondDoc).containsEntry("kind", "gauge");
  }

  @Test
  @DisplayName("条数阈值触发 flush：批内含按日索引、确定性 _id 与全文档字段")
  void flushesOnBatchSizeWithDeterministicIdAndDailyIndex() throws Exception {
    newWriter(2, Duration.ofSeconds(60), 100);
    writer.offer(sample(SampleKind.COUNTER, 15.0, "hash-1"), 15.0);
    writer.offer(sample(SampleKind.COUNTER, 15.0, "hash-1"), 15.0);

    ArgumentCaptor<BulkRequest> captor = ArgumentCaptor.forClass(BulkRequest.class);
    verify(client, timeout(5000)).bulk(captor.capture());
    BulkRequest request = captor.getValue();
    assertThat(request.operations()).hasSize(2);
    assertThat(request.operations().get(0).index().index())
        .isEqualTo(EsBulkWriter.indexName(TS))
        .startsWith("mon-metric-")
        .matches("^mon-metric-\\d{4}\\.\\d{2}\\.\\d{2}$");
    assertThat(request.operations().get(0).index().id())
        .isEqualTo(EsBulkWriter.docId(TS, "demo", "10.0.0.1:8080",
            "tool_calls_total", "hash-1", "counter_delta"));
    @SuppressWarnings("unchecked")
    Map<String, Object> source =
        (Map<String, Object>) request.operations().get(0).index().document();
    assertThat(source)
        .containsEntry("app", "demo")
        .containsEntry("instance", "10.0.0.1:8080")
        .containsEntry("metric", "tool_calls_total")
        .containsEntry("labels_hash", "hash-1")
        .containsEntry("kind", "counter_delta")
        .containsEntry("value", 15.0);
    assertThat(source.get("labels"))
        .isEqualTo(Map.of("tool", "search", "provider", "openai"));
  }

  @Test
  @DisplayName("时间阈值触发 flush：单条不足批数也按 flushInterval 落盘")
  void flushesOnTimeInterval() throws Exception {
    newWriter(1000, Duration.ofMillis(200), 100);
    writer.offer(sample(SampleKind.GAUGE, 7.0, "hash-1"), 7.0);
    verify(client, timeout(3000)).bulk(any(BulkRequest.class));
  }

  @Test
  @DisplayName("失败重试恰 1 次后进死信语义：veritas_es_bulk_failures_total 计数")
  void retryOnceThenDeadLetterCounted() throws Exception {
    when(client.bulk(any(BulkRequest.class))).thenThrow(new IOException("es down"));
    newWriter(1, Duration.ofSeconds(60), 100);
    writer.offer(sample(SampleKind.GAUGE, 1.0, "hash-1"), 1.0);

    verify(client, timeout(5000).times(2)).bulk(any(BulkRequest.class));
    awaitFailureCount(1.0);
  }

  @Test
  @DisplayName("队列打满触发背压：offer 被拒返回 false 并回调（上层暂停拉取）")
  void backpressureFiresWhenQueueFull() throws Exception {
    CountDownLatch flushEntered = new CountDownLatch(1);
    CountDownLatch releaseFlush = new CountDownLatch(1);
    BulkResponse ok = mock(BulkResponse.class);
    when(ok.errors()).thenReturn(false);
    when(client.bulk(any(BulkRequest.class))).thenAnswer(invocation -> {
      flushEntered.countDown();
      releaseFlush.await();
      return ok;
    });
    newWriter(1, Duration.ofSeconds(60), 1);
    AtomicBoolean paused = new AtomicBoolean(false);
    writer.setBackpressureListener(() -> paused.set(true));

    assertThat(writer.offer(sample(SampleKind.GAUGE, 1.0, "hash-1"), 1.0)).isTrue();
    assertThat(flushEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    // worker 卡在 flush：队列容量 2，第 2 条占位、第 3 条被拒并触发背压
    assertThat(writer.offer(sample(SampleKind.GAUGE, 2.0, "hash-1"), 2.0)).isTrue();
    assertThat(writer.offer(sample(SampleKind.GAUGE, 3.0, "hash-1"), 3.0)).isFalse();
    assertThat(paused).isTrue();
    releaseFlush.countDown();
  }

  @Test
  @DisplayName("优雅停机：close 冲刷队列残余（未达双阈值的批也写出）")
  void closeFlushesRemainder() throws Exception {
    newWriter(1000, Duration.ofSeconds(60), 100);
    writer.offer(sample(SampleKind.GAUGE, 9.0, "hash-1"), 9.0);
    writer.close();
    verify(client).bulk(any(BulkRequest.class));
  }

  @Test
  @DisplayName("队列水位：queueUtilization 反映占用比（空 0 / 半满 0.5 / 满 1）")
  void queueUtilizationReflectsOccupancy() {
    newWriter(1000, Duration.ofSeconds(60), 4);
    assertThat(writer.queueUtilization()).isZero();

    writer.offer(sample(SampleKind.GAUGE, 1.0, "hash-1"), 1.0);
    writer.offer(sample(SampleKind.GAUGE, 2.0, "hash-2"), 2.0);
    assertThat(writer.queueUtilization()).isEqualTo(0.5);

    writer.offer(sample(SampleKind.GAUGE, 3.0, "hash-3"), 3.0);
    writer.offer(sample(SampleKind.GAUGE, 4.0, "hash-4"), 4.0);
    assertThat(writer.queueUtilization()).isEqualTo(1.0);
  }

  private void awaitFailureCount(double expected) throws Exception {
    long deadline = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < deadline) {
      if (registry.counter("veritas_es_bulk_failures_total").count() >= expected) {
        return;
      }
      Thread.sleep(20);
    }
    assertThat(registry.counter("veritas_es_bulk_failures_total").count())
        .isEqualTo(expected);
  }
}
