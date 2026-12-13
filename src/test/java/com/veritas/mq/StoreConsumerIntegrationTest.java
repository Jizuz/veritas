package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.veritas.compute.MetricSnapshot;
import com.veritas.discovery.DiscoveryHealthChecker;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import com.veritas.store.redis.SnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;

/**
 * 存储消费者全链集成测试（design「消费流程设计」Testcontainers MQ+ES+Redis）：
 * 生产 → 顺序消费 → 存储序列（快照/差值/ES/实时层）→ ACK；重复消费差值 0、
 * ACK 前崩溃重投不丢不重（幂等 _id）、毒消息重试超限进死信。
 */
@SpringBootTest(properties = {
        "spring.profiles.active=test",
        "rocketmq.producer.group=veritas-producer",
        "veritas.selfcheck.enabled=false",
        "veritas.mq.consumer-max-retries=2",
        "veritas.store.bulk.max-actions=1",
        "veritas.store.bulk.flush-interval=1s"
})
class StoreConsumerIntegrationTest {

    private static final Network MQ_NETWORK = Network.newNetwork();

    private static final GenericContainer<?> NAMESRV =
            new GenericContainer<>(DockerImageName.parse("apache/rocketmq:5.3.2"))
                    .withNetwork(MQ_NETWORK)
                    .withNetworkAliases("namesrv")
                    .withEnv("JAVA_OPT_EXT", "-Xms256m -Xmx256m")
                    .withCommand("sh", "mqnamesrv")
                    .withExposedPorts(9876)
                    .waitingFor(Wait.forLogMessage(".*Name Server boot success.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(2)));

    private static final GenericContainer<?> BROKER =
            new GenericContainer<>(DockerImageName.parse("apache/rocketmq:5.3.2"))
                    .withNetwork(MQ_NETWORK)
                    .withEnv("JAVA_OPT_EXT", "-Xms256m -Xmx256m")
                    .withCopyToContainer(MountableFile.forClasspathResource("broker.conf"),
                            "/home/rocketmq/broker.conf")
                    .withCommand("sh", "mqbroker", "-n", "namesrv:9876", "-c",
                            "/home/rocketmq/broker.conf")
                    .withCreateContainerCmdModifier(StoreConsumerIntegrationTest::bindBrokerPort)
                    .waitingFor(Wait.forLogMessage(".*boot success.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));
    private static final ElasticsearchContainer ES =
            new ElasticsearchContainer(
                    DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4"))
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms256m -Xmx512m")
                    .withCreateContainerCmdModifier(cmd -> cmd.withMemory(900L * 1024 * 1024));

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(1)));

    static {
        ES.setWaitStrategy(Wait.forHttp("/").forPort(9200).forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(2)));
        NAMESRV.start();
        BROKER.start();
        ES.start();
        REDIS.start();
    }

    private static void bindBrokerPort(CreateContainerCmd cmd) {
        // broker.conf brokerIP1=127.0.0.1 / listenPort=20911：宿主侧客户端经
        // 20911 直连测试 broker（避开本机常驻 MQ 的 10911）
        cmd.withHostConfig(cmd.getHostConfig().withPortBindings(
                new PortBinding(Ports.Binding.bindPort(20911), ExposedPort.tcp(20911))));
    }

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("rocketmq.name-server", () -> "127.0.0.1:" + NAMESRV.getMappedPort(9876));
        registry.add("TEST_ES_URIS", () -> "http://" + ES.getHttpHostAddress());
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @MockBean
    DiscoveryHealthChecker discoveryHealthChecker;

    @Autowired
    private MetricProducer producer;

    @Autowired
    private RocketMQTemplate rocketMQTemplate;

    @Autowired
    private SnapshotStore snapshotStore;

    @SpyBean
    private SnapshotStore snapshotStoreSpy;

    @Autowired
    private RealtimeWriter realtimeWriter;

    @Autowired
    private ElasticsearchClient esClient;

    @Autowired
    private MeterRegistry registry;

    private ParsedSample sample(String app, String metric, long ts, double value,
                                SampleKind kind) {
        return new ParsedSample(app, "inst-1", ts, metric, Map.of("job", "j"), value, kind,
                "hash-1");
    }

    /**
     * 轮询取 ES 文档（未落盘/索引未建返回 null，refresh 后由 Awaitility 重试）。
     */
    private ObjectNode fetchDoc(String index, String docId) throws Exception {
        try {
            if (esClient.get(g -> g.index(index).id(docId), ObjectNode.class).found()) {
                return esClient.get(g -> g.index(index).id(docId), ObjectNode.class).source();
            }
        } catch (Exception notFoundYet) {
            // 文档/索引尚未出现：refresh 后重试
        }
        try {
            esClient.indices().refresh(r -> r.index(index));
        } catch (Exception ignored) {
            // 索引尚未创建时 refresh 失败无碍
        }
        return null;
    }

    @Test
    @DisplayName("闭环：首采建快照/实时层；增量产 ES 文档（delta 值）+ 快照推进 + ACK")
    void endToEndPipeline() throws Exception {
        String app = "app-e2e";
        String metric = "http_requests_total";
        ParsedSample first = sample(app, metric, 1_000L, 100.0, SampleKind.COUNTER);
        ParsedSample second = sample(app, metric, 1_030L, 150.0, SampleKind.COUNTER);

        producer.send(first);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(snapshotStore.read(app, "inst-1", metric, "hash-1"))
                        .isEqualTo(new MetricSnapshot(1_000L, 100.0)));
        assertThat(realtimeWriter.read(app, metric, "hash-1")).isPresent()
                .hasValue(100.0);

        producer.send(second);
        String index = EsBulkWriter.indexName(1_030L);
        String docId = EsBulkWriter.docId(1_030L, app, "inst-1", metric, "hash-1",
                "counter_delta");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            ObjectNode doc = fetchDoc(index, docId);
            assertThat(doc).isNotNull();
            assertThat(doc.get("value").asDouble()).isEqualTo(50.0);
        });
        assertThat(snapshotStore.read(app, "inst-1", metric, "hash-1"))
                .isEqualTo(new MetricSnapshot(1_030L, 150.0));
        assertThat(realtimeWriter.read(app, metric, "hash-1")).isPresent()
                .hasValue(150.0);
    }

    @Test
    @DisplayName("重复消费（同 ts 同 v 两投）：第二次无 ES 文档；乱序旧采样被丢弃")
    void duplicateAndStaleDeliveriesProduceNoExtraDocuments() throws Exception {
        String app = "app-dup";
        String metric = "http_requests_total";
        producer.send(sample(app, metric, 3_000L, 100.0, SampleKind.COUNTER));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(snapshotStore.read(app, "inst-1", metric, "hash-1"))
                        .isEqualTo(new MetricSnapshot(3_000L, 100.0)));

        producer.send(sample(app, metric, 3_030L, 130.0, SampleKind.COUNTER));
        producer.send(sample(app, metric, 3_030L, 130.0, SampleKind.COUNTER));
        producer.send(sample(app, metric, 3_020L, 120.0, SampleKind.COUNTER));

        String index = EsBulkWriter.indexName(3_030L);
        String docId = EsBulkWriter.docId(3_030L, app, "inst-1", metric, "hash-1",
                "counter_delta");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            ObjectNode doc = fetchDoc(index, docId);
            assertThat(doc).isNotNull();
            assertThat(doc.get("value").asDouble()).isEqualTo(30.0);
        });
        // 乱序旧采样（3_020）不推进快照：快照停留 3_030/130
        await().during(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(snapshotStore.read(app, "inst-1", metric, "hash-1"))
                        .isEqualTo(new MetricSnapshot(3_030L, 130.0)));
    }

    @Test
    @DisplayName("ACK 前崩溃（advance 首次失败）：重投后幂等 _id 不丢不重，快照最终正确")
    void crashBeforeAckRedeliversExactlyOnce() throws Exception {
        String app = "app-crash";
        String metric = "http_requests_total";
        producer.send(sample(app, metric, 1_000L, 100.0, SampleKind.COUNTER));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(snapshotStoreSpy.read(app, "inst-1", metric, "hash-1"))
                        .isEqualTo(new MetricSnapshot(1_000L, 100.0)));

        // advance 第一次（ts=2_000）抛异常模拟 ACK 前崩溃：ES 已入队但快照未推进
        java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer((InvocationOnMock invocation) -> {
            MetricSnapshot snapshot = invocation.getArgument(4);
            if (snapshot.ts() == 2_000L && failures.compareAndSet(0, 1)) {
                throw new IllegalStateException("模拟 ACK 前崩溃");
            }
            return invocation.callRealMethod();
        }).when(snapshotStoreSpy).advance(anyString(), anyString(), anyString(), anyString(),
                any());

        producer.send(sample(app, metric, 2_000L, 150.0, SampleKind.COUNTER));

        String index = EsBulkWriter.indexName(2_000L);
        String docId = EsBulkWriter.docId(2_000L, app, "inst-1", metric, "hash-1",
                "counter_delta");
        // 重投后消费成功：文档恰一份（幂等 _id 覆盖去重）+ 快照推进
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            ObjectNode doc = fetchDoc(index, docId);
            assertThat(doc).isNotNull();
            assertThat(doc.get("value").asDouble()).isEqualTo(50.0);
        });
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(snapshotStoreSpy.read(app, "inst-1", metric, "hash-1"))
                        .isEqualTo(new MetricSnapshot(2_000L, 150.0)));
    }

    @Test
    @DisplayName("毒消息重试超限（max-retries=2）：转死信 Topic + veritas_mq_dlt_total 计数")
    void poisonMessageGoesToDeadLetterTopic() throws Exception {
        // 先起 witness（DLT topic 路由发现周期约 30s，需覆盖 broker 自动建 topic 时序）
        DefaultMQPushConsumer witness = new DefaultMQPushConsumer("dlt-witness");
        witness.setNamesrvAddr("127.0.0.1:" + NAMESRV.getMappedPort(9876));
        witness.subscribe("veritas-metric-dlt", "*");
        CountDownLatch deadLetterReceived = new CountDownLatch(1);
        witness.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> {
            deadLetterReceived.countDown();
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        witness.start();
        try {
            String shardingKey = "app-dlt|inst-1|metric-dlt|hash-p";
            rocketMQTemplate.syncSendOrderly("veritas-metric-delta", "not-json", shardingKey);

            assertThat(deadLetterReceived.await(60, TimeUnit.SECONDS))
                    .as("死信消息应被 witness 消费者收到").isTrue();
        } finally {
            witness.shutdown();
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(registry.counter("veritas_mq_dlt_total").count()).isGreaterThanOrEqualTo(1.0));
    }
}

