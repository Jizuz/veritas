package com.veritas.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import java.time.Duration;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * ES 启动初始化集成测试（design「生产级加固设计」启动自检 + 存储设计幂等创建）：
 * 模板 `mon-metric-template` 与 ILM `mon-metric-ilm` 幂等创建（二次执行不报错）。
 */
class EsBootstrapTest {

  private static final DockerImageName ES_IMAGE =
      DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

  private static ElasticsearchContainer es;
  private static ElasticsearchClient client;
  private static RestClient restClient;

  @BeforeAll
  static void startEs() {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(), "Docker 不可用，跳过 ES 集成测试");
    es = new ElasticsearchContainer(ES_IMAGE)
        // module 对 8.x 默认启用 security（密码 + TLS 自签）→ 明文 http 连 9200 会被断开；
        // EsBootstrap 生产默认内网无 TLS，测试容器对齐禁用 security
        .withEnv("xpack.security.enabled", "false")
        // 本机 Docker Desktop 内存受限（多容器并存）：限堆防 OOM（exit 137 → 连接闪断）
        .withEnv("ES_JAVA_OPTS", "-Xms256m -Xmx512m")
        .withCreateContainerCmdModifier(cmd -> cmd.withMemory(900L * 1024 * 1024));
    // module 默认等日志 "started"（与 HTTP 层 ready 存在竞态）→ 显式改为等 HTTP 200
    es.setWaitStrategy(Wait.forHttp("/").forPort(9200).forStatusCode(200)
        .withStartupTimeout(Duration.ofMinutes(2)));
    es.start();
    restClient = RestClient.builder(HttpHost.create(es.getHttpHostAddress())).build();
    client = new ElasticsearchClient(
        new RestClientTransport(restClient, new JacksonJsonpMapper()));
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
      es.stop();
    }
  }

  @Test
  @DisplayName("模板与 ILM 幂等创建：连续两次 check 均不报错且资源存在")
  void templateAndIlmCreatedIdempotently() throws Exception {
    EsBootstrap bootstrap = new EsBootstrap(client, restClient);

    assertThatCode(() -> bootstrap.check()).doesNotThrowAnyException();
    assertThatCode(() -> bootstrap.check()).doesNotThrowAnyException();

    assertThat(
            client.indices().getIndexTemplate(it -> it.name("mon-metric-template"))
                .indexTemplates())
        .isNotEmpty();
    assertThat(
            client.ilm().getLifecycle(g -> g.name("mon-metric-ilm")).result())
        .isNotNull();
  }
}
