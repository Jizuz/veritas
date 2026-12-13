package com.veritas.store;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ES bulk 写入器（design「存储设计」写侧）：内存队列（上限 + 水位 gauge）→ 双阈值
 * （条数/时间）批量 flush → 确定性 `_id=SHA-256(ts+app+instance+metric+labels_hash+kind)`
 * 幂等覆盖；失败重试 1 次后进死信语义（计数 + ERROR）；队列满触发背压回调（上层暂停拉取）。
 */
public class EsBulkWriter implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(EsBulkWriter.class);
  private static final DateTimeFormatter DAY_FORMATTER =
      DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZoneOffset.UTC);

  private final ElasticsearchClient client;
  private final BlockingQueue<Pending> queue;
  private final int capacity;
  private final AtomicLong enqueued = new AtomicLong();
  private final AtomicLong outstanding = new AtomicLong();
  private final Counter failures;
  private final Counter docFailures;
  private final int maxActions;
  private final long flushIntervalMillis;
  private final Thread worker;
  private final CountDownLatch stopped = new CountDownLatch(1);
  private volatile Runnable backpressureListener;
  private volatile boolean closed;

  public EsBulkWriter(VeritasProperties properties, ElasticsearchClient client,
      MeterRegistry registry) {
    this.client = client;
    this.queue = new ArrayBlockingQueue<>(
        Math.max(1, properties.getStore().getQueueCapacity()));
    this.capacity = Math.max(1, properties.getStore().getQueueCapacity());
    this.maxActions = Math.max(1, properties.getStore().getBulk().getMaxActions());
    this.flushIntervalMillis =
        Math.max(1, properties.getStore().getBulk().getFlushInterval().toMillis());
    this.failures = registry.counter("veritas_es_bulk_failures_total");
    this.docFailures = registry.counter("veritas_es_bulk_doc_failures_total");
    Gauge.builder("veritas_es_queue_size", enqueued, AtomicLong::doubleValue)
        .register(registry);
    this.worker = new Thread(this::runWorker, "es-bulk-writer");
    this.worker.setDaemon(true);
    this.worker.start();
  }

  /** 确定性幂等键：成分不含 value（同 ts 覆盖去重；labels 顺序无关——仅 hash 进键）。 */
  public static String docId(long ts, String app, String instance, String metric,
      String labelsHash, String kind) {
    String raw = ts + "|" + app + "|" + instance + "|" + metric + "|" + labelsHash
        + "|" + kind;
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      StringBuilder hex = new StringBuilder(64);
      for (byte b : digest.digest(raw.getBytes(StandardCharsets.UTF_8))) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16))
            .append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
    }
  }

  /** 按日滚动索引名 `mon-metric-{yyyy.MM.dd}`（UTC——多实例同 ts 定同一索引）。 */
  public static String indexName(long ts) {
    return "mon-metric-" + DAY_FORMATTER.format(Instant.ofEpochMilli(ts));
  }

  /** 队列打满（offer 被拒）时触发（上层暂停拉取）。 */
  public void setBackpressureListener(Runnable listener) {
    this.backpressureListener = listener;
  }

  /** 队列水位（0..1，背压控制器判定暂停/恢复）——未落盘 pending 数 / 容量。 */
  public double queueUtilization() {
    return outstanding.get() / (double) capacity;
  }

  public boolean offer(ParsedSample sample, double delta) {
    if (closed) {
      return false;
    }
    String kind = sample.kind() == SampleKind.COUNTER ? "counter_delta" : "gauge";
    Pending pending = new Pending(sample, delta, kind, docId(sample.ts(),
        sample.app(), sample.instance(), sample.metric(), sample.labelsHash(), kind),
        indexName(sample.ts()));
    if (queue.offer(pending)) {
      enqueued.incrementAndGet();
      outstanding.incrementAndGet();
      return true;
    }
    Runnable listener = backpressureListener;
    if (listener != null) {
      listener.run();
    }
    return false;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    worker.interrupt();
    try {
      stopped.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    drainRemainder();
  }

  private void drainRemainder() {
    List<Pending> rest = new ArrayList<>();
    queue.drainTo(rest);
    if (rest.isEmpty()) {
      return;
    }
    enqueued.addAndGet(-rest.size());
    flush(rest);
  }

  private void runWorker() {
    List<Pending> batch = new ArrayList<>(maxActions);
    try {
      while (!closed || !queue.isEmpty()) {
        Pending pending = queue.poll(flushIntervalMillis, TimeUnit.MILLISECONDS);
        if (pending != null) {
          enqueued.decrementAndGet();
          batch.add(pending);
        }
        if (!batch.isEmpty() && (batch.size() >= maxActions || pending == null)) {
          flush(batch);
          batch = new ArrayList<>(maxActions);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      if (!batch.isEmpty()) {
        flush(batch);
      }
      stopped.countDown();
    }
  }

  private void flush(List<Pending> batch) {
    BulkRequest.Builder builder = new BulkRequest.Builder();
    for (Pending pending : batch) {
      builder.operations(op -> op.index(idx -> idx
          .index(pending.indexName())
          .id(pending.docId())
          .document(buildDocument(pending))));
    }
    BulkRequest request = builder.build();
    try {
      handleResponse(client.bulk(request), batch.size());
    } catch (IOException first) {
      try {
        handleResponse(client.bulk(request), batch.size());
      } catch (IOException second) {
        failures.increment();
        LOG.error("ES bulk 写入失败（已重试 1 次），死信丢弃 {} 条指标文档：{}",
            batch.size(), second.getMessage());
      }
    }
    // pending 已消化（落盘或死信丢弃）：背压水位回落
    outstanding.addAndGet(-batch.size());
  }

  private void handleResponse(BulkResponse response, int size) {
    if (response.errors()) {
      docFailures.increment(size);
      LOG.error("ES bulk 部分失败：{} 条操作存在错误", size);
    }
  }

  private Map<String, Object> buildDocument(Pending pending) {
    ParsedSample sample = pending.sample();
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("ts", sample.ts());
    doc.put("app", sample.app());
    doc.put("instance", sample.instance());
    doc.put("metric", sample.metric());
    doc.put("labels", sample.labels());
    doc.put("labels_hash", sample.labelsHash());
    doc.put("kind", pending.kind());
    doc.put("value", pending.value());
    return doc;
  }

  private record Pending(ParsedSample sample, double value, String kind,
      String docId, String indexName) {}
}
