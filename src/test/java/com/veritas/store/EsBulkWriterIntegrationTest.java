package com.veritas.store;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.LinkedHashMap;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * EsBulkWriter 集成测试（design「存储设计」：Testcontainers ES）：bulk 落盘可查
 * （模板映射生效字段可读）、同 _id 覆盖去重（不产生双文档）。
 */
class EsBulkWriterIntegrationTest {

  private static final DockerImageName ES_IMAGE =
      DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

  private static ElasticsearchContainer es;
  private static ElasticsearchClient client;
  private static RestClient restClient;

  private EsBulkWriter writer;

  @BeforeAll
  static void startEs() throws Exception {
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(), "Docker 不可用，跳过 ES 集成测试");
    es = new ElasticsearchContainer(ES_IMAGE)
        .withEnv("xpack.security.enabled", "false")
        .withEnv("ES_JAVA_OPTS", "-Xms256m -Xmx512m")
        .withCreateContainerCmdModifier(cmd -> cmd.withMemory(900L * 1024 * 1024));
    es.setWaitStrategy(Wait.forHttp("/").forPort(9200).forStatusCode(200)
        .withStartupTimeout(Duration.ofMinutes(2)));
    es.start();
    restClient = RestClient.builder(HttpHost.create(es.getHttpHostAddress())).build();
    client = new ElasticsearchClient(
        new RestClientTransport(restClient, new JacksonJsonpMapper()));
    new EsBootstrap(client, restClient).check();
  }

  @AfterAll
  static void stopEs() {
    if (restClient != null) {
      try {
        restClient.close();
      } catch (Exception ignored) {
        // 关闭失败不影响测试结论
      }
    }
    if (es != null) {
      es.close();
    }
  }

  @AfterEach
  void closeWriter() {
    if (writer != null) {
      writer.close();
    }
  }

  @Test
  @DisplayName("bulk 可查：写入文档按 _id 取回且字段完整（模板映射生效）")
  void bulkWriteIsQueryable() throws Exception {
    writer = newWriter(1000, Duration.ofMillis(300));
    long ts = System.currentTimeMillis();
    writer.offer(sample(ts, SampleKind.COUNTER, "hash-int-1"), 15.5);

    String index = EsBulkWriter.indexName(ts);
    String id = EsBulkWriter.docId(ts, "demo", "10.0.0.1:8080",
        "tool_calls_total", "hash-int-1", "counter_delta");
    ObjectNode doc = awaitDoc(index, id);
    assertThat(doc.get("app").asText()).isEqualTo("demo");
    assertThat(doc.get("instance").asText()).isEqualTo("10.0.0.1:8080");
    assertThat(doc.get("metric").asText()).isEqualTo("tool_calls_total");
    assertThat(doc.get("labels_hash").asText()).isEqualTo("hash-int-1");
    assertThat(doc.get("kind").asText()).isEqualTo("counter_delta");
    assertThat(doc.get("value").asDouble()).isEqualTo(15.5);
    assertThat(doc.get("ts").asLong()).isEqualTo(ts);
    assertThat(doc.get("labels").get("tool").asText()).isEqualTo("search");
    assertThat(doc.get("labels").get("provider").asText()).isEqualTo("openai");
  }

  @Test
  @DisplayName("同 _id 覆盖：重复同 series（同 ts+labels_hash+kind）不双写，值以后者为准")
  void sameDocIdOverwritesInsteadOfDuplicating() throws Exception {
    writer = newWriter(1000, Duration.ofSeconds(60));
    long ts = System.currentTimeMillis();
    ParsedSample series = sample(ts, SampleKind.COUNTER, "hash-int-2");
    writer.offer(series, 1.0);
    writer.offer(series, 2.0);
    writer.close();

    String index = EsBulkWriter.indexName(ts);
    String id = EsBulkWriter.docId(ts, "demo", "10.0.0.1:8080",
        "tool_calls_total", "hash-int-2", "counter_delta");
    ObjectNode doc = awaitDoc(index, id);
    assertThat(doc.get("value").asDouble()).isEqualTo(2.0);
    // count 走 search 语义（非 realtime），需显式 refresh 后才可见
    client.indices().refresh(r -> r.index(index));
    long total = client.count(c -> c.index(index)
        .query(q -> q.term(t -> t.field("labels_hash").value("hash-int-2")))).count();
    assertThat(total).isEqualTo(1);
  }

  private EsBulkWriter newWriter(int maxActions, Duration interval) {
    VeritasProperties properties = new VeritasProperties();
    properties.getStore().setQueueCapacity(10_000);
    properties.getStore().getBulk().setMaxActions(maxActions);
    properties.getStore().getBulk().setFlushInterval(interval);
    return new EsBulkWriter(properties, client, new SimpleMeterRegistry());
  }

  private ParsedSample sample(long ts, SampleKind kind, String labelsHash) {
    LinkedHashMap<String, String> labels = new LinkedHashMap<>();
    labels.put("tool", "search");
    labels.put("provider", "openai");
    return new ParsedSample("demo", "10.0.0.1:8080", ts, "tool_calls_total",
        labels, 0.0, kind, labelsHash);
  }

  private ObjectNode awaitDoc(String index, String id) throws Exception {
    for (int i = 0; i < 50; i++) {
      try {
        if (client.get(g -> g.index(index).id(id), ObjectNode.class).found()) {
          return client.get(g -> g.index(index).id(id), ObjectNode.class).source();
        }
      } catch (Exception ignored) {
        // 索引/文档尚未出现：refresh 后重试
      }
      try {
        client.indices().refresh(r -> r.index(index));
      } catch (Exception ignored) {
        // 索引尚不存在
      }
      Thread.sleep(200);
    }
    throw new AssertionError("文档未出现 index=" + index + " id=" + id);
  }
}
