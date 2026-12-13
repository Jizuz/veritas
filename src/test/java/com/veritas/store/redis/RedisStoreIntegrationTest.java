package com.veritas.store.redis;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.compute.MetricSnapshot;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Redis 快照/实时层集成测试（Testcontainers Redis，design「Redis缓存设计」）：
 * 快照往返 + JSON 结构 + 无 TTL；实时层 TTL 2 分钟生效。
 */
class RedisStoreIntegrationTest {

  private static final DockerImageName REDIS_IMAGE =
      DockerImageName.parse("redis:7.2-alpine");

  private static GenericContainer<?> redis;
  private static LettuceConnectionFactory connectionFactory;
  private static StringRedisTemplate template;

  private RedisSnapshotStore store;
  private RedisRealtimeWriter writer;

  @BeforeAll
  static void startRedis() {
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(), "Docker 不可用，跳过 Redis 集成测试");
    redis = new GenericContainer<>(REDIS_IMAGE)
        .withExposedPorts(6379)
        .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)
            .withStartupTimeout(Duration.ofMinutes(2)));
    redis.start();
    RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
        redis.getHost(), redis.getMappedPort(6379));
    connectionFactory = new LettuceConnectionFactory(config);
    connectionFactory.afterPropertiesSet();
    template = new StringRedisTemplate(connectionFactory);
  }

  @AfterAll
  static void stopRedis() {
    if (connectionFactory != null) {
      connectionFactory.destroy();
    }
    if (redis != null) {
      redis.close();
    }
  }

  @BeforeEach
  void setUp() {
    store = new RedisSnapshotStore(template, new ObjectMapper());
    writer = new RedisRealtimeWriter(template);
  }

  @AfterEach
  void cleanKeys() {
    template.delete("metrics:last:demo:10.0.0.1:8080");
    template.delete(RealtimeWriter.key("demo", "tool_calls_total", "h1"));
  }

  @Test
  @DisplayName("快照往返：advance → read 还原 MetricSnapshot；Hash 无 TTL")
  void snapshotRoundTripAndNoTtl() {
    MetricSnapshot snapshot = new MetricSnapshot(1_740_000_000_000L, 12.5);
    store.advance("demo", "10.0.0.1:8080", "tool_calls_total", "h1", snapshot);

    assertThat(store.read("demo", "10.0.0.1:8080", "tool_calls_total", "h1"))
        .isEqualTo(snapshot);
    assertThat(template.getExpire(
        SnapshotStore.lastKey("demo", "10.0.0.1:8080"))).isEqualTo(-1);
  }

  @Test
  @DisplayName("实时层：refresh → read 命中；TTL 生效（0 < 剩余 ≤ 120s）")
  void realtimeRefreshWithTtl() {
    writer.refresh("demo", "tool_calls_total", "h1", 12.5);

    assertThat(writer.read("demo", "tool_calls_total", "h1")).isPresent().hasValue(12.5);
    Long expire = template.getExpire(RealtimeWriter.key("demo", "tool_calls_total", "h1"));
    assertThat(expire).isPositive().isLessThanOrEqualTo(120);
  }
}
