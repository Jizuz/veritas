package com.veritas.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.VeritasApplication;
import com.veritas.discovery.VeritasClusterView;
import com.veritas.store.EsBulkWriter;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.sun.net.httpserver.HttpServer;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
 * 端到端验收（tasks.md 任务20，design 验收断言服务端侧）：
 * Testcontainers 全家桶（ES+Redis+RocketMQ namesrv+broker）+ demo /metrics 桩
 * —— 抓取 → 差值 → MQ → 消费 → ES/Redis 双写 → 查询 API 全闭环。
 *
 * <p>用例：①A3 目标注入自动纳管 + 闭环对拍（API sum vs 手工 ES）+ 双写一致
 * + A9 零侵入（停 veritas 桩无感）；②崩溃恢复（服务停止期间消息留存 MQ，
 * 重启消费补齐且幂等 _id 不重）；③双实例 hash 分片（互斥无遗漏）。
 *
 * <p>MQ 全语义（不丢不重/死信/ACK 前崩溃重投）见 {@code StoreConsumerIntegrationTest}；
 * P99 对拍（A2）与费用对账见 {@code QueryMetricsTest}/{@code CostPipelineInlineTest}。
 */
@Tag("e2e")
class E2eVerificationTest {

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
                    .withCreateContainerCmdModifier(E2eVerificationTest::bindBrokerPort)
                    .waitingFor(Wait.forLogMessage(".*boot success.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));

    private static final ElasticsearchContainer ES =
            new ElasticsearchContainer(
                    DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4"))
                    .withEnv("xpack.security.enabled", "false")
                    // e2e 长时全链写入：heap 相等（bootstrap check）+ 容器 limit 2G 留足 direct/堆外余量
                    // （宿主 docker VM 常驻容器多，900m limit 顶格会 throttle 致 503 no_shard）
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                    .withCreateContainerCmdModifier(cmd -> cmd.withMemory(2L * 1024 * 1024 * 1024));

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
        disableEsDiskWatermark();
    }

    /** 宿主磁盘高水位时 ES flood stage 会剔除 shard（503 no_shard_available）——e2e 数据量极小，关闭磁盘阈值判定。 */
    private static void disableEsDiskWatermark() {
        try (org.elasticsearch.client.RestClient rc = org.elasticsearch.client.RestClient
                .builder(org.apache.http.HttpHost.create("http://" + ES.getHttpHostAddress()))
                .build()) {
            org.elasticsearch.client.Request req = new org.elasticsearch.client.Request(
                    "PUT", "/_cluster/settings");
            req.setJsonEntity("{\"transient\":"
                    + "{\"cluster.routing.allocation.disk.threshold_enabled\":false}}");
            rc.performRequest(req);
        } catch (Exception e) {
            throw new IllegalStateException("关闭 ES 磁盘水位阈值失败", e);
        }
    }

    private static void bindBrokerPort(CreateContainerCmd cmd) {
        // broker.conf brokerIP1=127.0.0.1 / listenPort=20911：宿主侧直连测试 broker
        cmd.withHostConfig(cmd.getHostConfig().withPortBindings(
                new PortBinding(Ports.Binding.bindPort(20911), ExposedPort.tcp(20911))));
    }

    private static final ObjectMapper OM = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 测试自有 ES client（独立于 Spring context 生命周期——崩溃恢复用例跨 context 存活）。 */
    private static ElasticsearchClient esClient() {
        org.elasticsearch.client.RestClient restClient = org.elasticsearch.client.RestClient
                .builder(org.apache.http.HttpHost.create("http://" + ES.getHttpHostAddress()))
                .build();
        return new ElasticsearchClient(new co.elastic.clients.transport.rest_client
                .RestClientTransport(restClient,
                new co.elastic.clients.json.jackson.JacksonJsonpMapper(OM)));
    }

    // ------------------------------------------------------------------
    // demo /metrics 桩：Prometheus 文本（counter 每轮 +10、gauge 每轮 +100），
    // 记录抓取次数与 handler 异常——A9 断言「停 veritas 业务零感知」的观测面。
    // ------------------------------------------------------------------
    static final class DemoMetricsStub implements AutoCloseable {
        private final HttpServer server;
        private final AtomicLong scrapes = new AtomicLong();
        private final AtomicLong errors = new AtomicLong();

        DemoMetricsStub() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/metrics", exchange -> {
                try {
                    long n = scrapes.incrementAndGet();
                    byte[] body = metricsText(n).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type",
                            "text/plain; version=0.0.4");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        private static String metricsText(long n) {
            return "# HELP demo_requests_total Demo total requests.\n"
                    + "# TYPE demo_requests_total counter\n"
                    + "demo_requests_total{kind=\"primary\"} " + (100 + 10 * n) + "\n"
                    + "# HELP demo_heap_bytes Demo heap usage.\n"
                    + "# TYPE demo_heap_bytes gauge\n"
                    + "demo_heap_bytes{kind=\"primary\"} " + (1_000_000_000L + 100 * n) + "\n";
        }

        int port() {
            return server.getAddress().getPort();
        }

        long scrapes() {
            return scrapes.get();
        }

        long errors() {
            return errors.get();
        }

        boolean healthy() throws Exception {
            HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port() + "/metrics"))
                    .timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200 && resp.body().contains("demo_requests_total");
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------
    // 双实例分片：固定集群视角（vi-1/vi-2），同名 bean 覆盖 StandaloneClusterView。
    // ------------------------------------------------------------------
    @Configuration
    static class TestClusterViewConfig {
        @Bean
        VeritasClusterView standaloneClusterView(@Value("${e2e.selfKey:standalone}") String self) {
            return new VeritasClusterView() {
                @Override
                public String selfKey() {
                    return self;
                }

                @Override
                public List<String> veritasInstanceKeys() {
                    return List.of("vi-1", "vi-2");
                }
            };
        }
    }

    /** 起一个 veritas 实例（web 随机端口、抓取 1s、bulk 即刷）。selfKey 非空时模拟双实例。 */
    private ConfigurableApplicationContext startApp(String selfKey, String targets) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.profiles.active=test",
                "--spring.main.web-application-type=servlet",
                "--server.port=0",
                "--veritas.selfcheck.enabled=false",
                "--rocketmq.producer.group=veritas-producer",
                "--rocketmq.name-server=127.0.0.1:" + NAMESRV.getMappedPort(9876),
                "--spring.elasticsearch.uris=http://" + ES.getHttpHostAddress(),
                "--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--veritas.scrape.interval=1s",
                "--veritas.scrape.timeout=2s",
                "--veritas.scrape.probe-interval=1",
                "--veritas.store.bulk.max-actions=1",
                "--veritas.store.bulk.flush-interval=500ms",
                "--veritas.scrape.targets=" + targets));
        SpringApplicationBuilder builder = new SpringApplicationBuilder(VeritasApplication.class);
        if (selfKey != null) {
            args.add("--spring.main.allow-bean-definition-overriding=true");
            args.add("--e2e.selfKey=" + selfKey);
            builder.sources(TestClusterViewConfig.class);
        }
        return builder.run(args.toArray(new String[0]));
    }

    private static int webPort(ConfigurableApplicationContext ctx) {
        return ctx.getBean(WebServerApplicationContext.class).getWebServer().getPort();
    }

    /** 调查询 API（GET /api/metrics/query），返回 data 节点。 */
    private static JsonNode queryApi(ConfigurableApplicationContext ctx, String query)
            throws Exception {
        HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + webPort(ctx)
                        + "/api/metrics/query" + query))
                .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode body = OM.readTree(resp.body());
        assertThat(body.get("code").asInt()).as("查询 API 应 code=0，实际 %s", resp.body())
                .isZero();
        return body.get("data");
    }

    /** 手工 ES：按 app/metric/kind 过滤 + 时间窗 sum 聚合（对拍基准，绕开服务实现）。 */
    private static double manualEsSum(ElasticsearchClient client, String metric, String kind,
            String app, long from, long to) throws Exception {
        co.elastic.clients.elasticsearch._types.aggregations.Aggregate agg =
                client.search(s -> s.index("mon-metric-*").size(0)
                        .query(q -> q.bool(b -> {
                            b.filter(f -> f.term(t -> t.field("metric").value(metric)));
                            b.filter(f -> f.term(t -> t.field("kind").value(kind)));
                            b.filter(f -> f.term(t -> t.field("app").value(app)));
                            b.filter(f -> f.range(r -> r.field("ts")
                                    .gte(co.elastic.clients.json.JsonData.of(from))
                                    .lte(co.elastic.clients.json.JsonData.of(to))));
                            return b;
                        }))
                        .aggregations("m", a -> a.sum(v -> v.field("value"))), Void.class)
                        .aggregations().get("m");
        return agg == null ? 0.0 : agg.sum().value();
    }

    /** 手工 ES：窗口内该 series 最新文档的 value（双写一致对拍基准）。 */
    private static Double manualEsLatest(ElasticsearchClient client, String metric, String kind,
            String app, long from, long to) throws Exception {
        List<co.elastic.clients.elasticsearch.core.search.Hit<JsonNode>> hits =
                client.search(s -> s.index("mon-metric-*").size(1)
                        .query(q -> q.bool(b -> {
                            b.filter(f -> f.term(t -> t.field("metric").value(metric)));
                            b.filter(f -> f.term(t -> t.field("kind").value(kind)));
                            b.filter(f -> f.term(t -> t.field("app").value(app)));
                            b.filter(f -> f.range(r -> r.field("ts")
                                    .gte(co.elastic.clients.json.JsonData.of(from))
                                    .lte(co.elastic.clients.json.JsonData.of(to))));
                            return b;
                        }))
                        .sort(o -> o.field(f -> f.field("ts").order(
                                co.elastic.clients.elasticsearch._types.SortOrder.Desc))),
                        JsonNode.class).hits().hits();
        return hits.isEmpty() ? null : hits.get(0).source().get("value").asDouble();
    }

    @Test
    @DisplayName("单实例闭环：A3 目标注入纳管 → 抓取差值 → MQ → ES 落盘 → 对拍 + 双写一致；A9 停服桩无感")
    void singleInstanceEndToEndFlow() throws Exception {
        long from = System.currentTimeMillis() - 60_000L;
        try (DemoMetricsStub demo = new DemoMetricsStub()) {
            ConfigurableApplicationContext ctx = startApp(null,
                    "demo@127.0.0.1:" + demo.port());
            try {
                ElasticsearchClient es = esClient();

                // A3：目标注入后注册表自动纳管（每轮 refresh 读静态清单，≤2min 语义）
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        !ctx.getBean(com.veritas.discovery.TargetRegistry.class).current().isEmpty());

                // 闭环：counter 两轮差值 10 → MQ → 消费 → ES counter_delta 落盘
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    double manual = manualEsSum(es, "demo_requests_total", "counter_delta",
                            "demo", from, System.currentTimeMillis() + 60_000L);
                    assertThat(manual).as("counter 差值应按轮累积 10*n").isGreaterThanOrEqualTo(10.0);
                });

                // 闭环：gauge 直落（无差值语义）
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(manualEsLatest(es, "demo_heap_bytes", "gauge",
                                "demo", from, System.currentTimeMillis() + 60_000L))
                                .isNotNull());

                // 对拍①：查询 API sum 聚合 == 手工 ES sum（服务实现 vs 独立基准逐值一致）。
                // to 取「查询前时刻」固定值：两查询共用同一窗口，期间新增文档 ts>to 不入窗。
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                    long to = System.currentTimeMillis();
                    double manualSum = manualEsSum(es, "demo_requests_total", "counter_delta",
                            "demo", from, to);
                    assertThat(manualSum).as("对拍基准应有数据").isGreaterThanOrEqualTo(10.0);
                    JsonNode data = queryApi(ctx, "?metric=demo_requests_total&from=" + from
                            + "&to=" + to + "&agg=sum&labels=app=demo");
                    assertThat(data.get("value").asDouble()).as("A2 对拍：API sum == 手工 ES sum")
                            .isEqualTo(manualSum, org.assertj.core.data.Offset.offset(1e-6));
                    assertThat(data.get("degraded").asBoolean()).isFalse();
                });

                // 双写一致③：实时层最新值 == ES 最新文档 value（Redis metrics:rt vs 快照层）
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                    Double esLatest = manualEsLatest(es, "demo_heap_bytes", "gauge",
                            "demo", from, System.currentTimeMillis() + 60_000L);
                    JsonNode rt = queryApi(ctx, "?metric=demo_heap_bytes&from=" + from
                            + "&to=" + (System.currentTimeMillis() + 60_000L)
                            + "&agg=sum&realtime=true&labels=app=demo,kind=primary");
                    assertThat(rt.get("value")).as("实时层应有值").isNotNull();
                    assertThat(rt.get("value").asDouble()).isEqualTo(esLatest);
                });
            } finally {
                long scrapesAtClose = demo.scrapes();
                ctx.close(); // 优雅停机全序列（任务 19：停调度 → flush → drain → 逐层关闭）
                // A9 零侵入：veritas 停机后 demo 桩仍健康服务、抓取停止、无 handler 异常
                await().during(Duration.ofSeconds(3)).untilAsserted(() ->
                        assertThat(demo.scrapes()).isEqualTo(scrapesAtClose));
                assertThat(demo.healthy()).as("A9：停 veritas 后业务桩无感").isTrue();
                assertThat(demo.errors()).as("A9：桩全程零异常").isZero();
            }
        }
    }

    @Test
    @DisplayName("崩溃恢复：停服期间外部消息留存 MQ → 重启消费补齐 → 幂等 _id 恰一份（任务19 场景③）")
    void mqBacklogSurvivesRestartAndCatchesUp() throws Exception {
        // 独立时间窗：ES 索引按天共享（同容器跨用例残留），窗从启动时刻起——闭环 await 不被前序用例数据秒过
        long from = System.currentTimeMillis() - 1_000L;
        try (DemoMetricsStub demo = new DemoMetricsStub()) {
            String target = "demo@127.0.0.1:" + demo.port();

            // 第一代实例：跑通闭环后优雅停机（此时无消费者在线）
            ConfigurableApplicationContext first = startApp(null, target);
            ElasticsearchClient es = esClient();
            try {
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                        assertThat(manualEsSum(es, "demo_requests_total", "counter_delta",
                                "demo", from, System.currentTimeMillis() + 60_000L))
                                .isGreaterThanOrEqualTo(10.0));
            } finally {
                first.close();
            }

            // 停服窗口：外部埋点链路投递一条孤立 gauge 采样 → 留存 MQ（无人消费）
            long ts = System.currentTimeMillis();
            Map<String, String> labels = Map.of("kind", "primary");
            com.veritas.scrape.parser.ParsedSample stranded = new com.veritas.scrape.parser.ParsedSample(
                    "demo", "127.0.0.1:" + demo.port(), ts, "demo_heap_bytes", labels,
                    1_234_567_890.0, com.veritas.scrape.parser.SampleKind.GAUGE,
                    com.veritas.scrape.parser.MetricParser.labelsHashOf(labels));
            String docId = EsBulkWriter.docId(ts, "demo", "127.0.0.1:" + demo.port(),
                    "demo_heap_bytes", stranded.labelsHash(), "gauge");
            String index = EsBulkWriter.indexName(ts);
            DefaultMQProducer external = new DefaultMQProducer("e2e-external-producer");
            external.setNamesrvAddr("127.0.0.1:" + NAMESRV.getMappedPort(9876));
            external.start();
            try {
                Message msg = new Message("veritas-metric-delta", "e2e-tag",
                        OM.writeValueAsBytes(stranded));
                String shardingKey = "demo|127.0.0.1:" + demo.port() + "|demo_heap_bytes|"
                        + stranded.labelsHash();
                SendResult result = external.send(msg, (mqs, m, arg) -> {
                    int idx = Math.abs(arg.hashCode() % mqs.size());
                    return mqs.get(Math.max(0, idx));
                }, shardingKey);
                assertThat(result.getSendStatus().name()).isEqualTo("SEND_OK");
            } finally {
                external.shutdown();
            }

            // 第二代实例重启：认领留存消息补齐落盘
            ConfigurableApplicationContext second = startApp(null, target);
            try {
                await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                    JsonNode doc = null;
                    try {
                        if (es.get(g -> g.index(index).id(docId), JsonNode.class).found()) {
                            doc = es.get(g -> g.index(index).id(docId), JsonNode.class).source();
                        }
                    } catch (Exception e) {
                        return; // 索引暂未建/未可见，Awaitility 重试
                    }
                    assertThat(doc).as("重启后留存消息应补齐落盘").isNotNull();
                    assertThat(doc.get("value").asDouble()).isEqualTo(1_234_567_890.0);
                    assertThat(doc.get("kind").asText()).isEqualTo("gauge");
                });
                // 幂等不重：恰一份（留存补齐 + 后续轮转同 _id 覆盖）。count 走搜索需先 refresh——
                // real-time get 可见（读 translog）不代表 search 可见（默认 1s refresh 间隔）
                es.indices().refresh(r -> r.index(index));
                long count = es.count(c -> c.index(index)
                        .query(q -> q.ids(i -> i.values(docId)))).count();
                assertThat(count).as("幂等 _id：文档恰一份").isEqualTo(1L);
            } finally {
                second.close();
            }
        }
    }

    @Test
    @DisplayName("双实例分片：两实例认领目标互斥无遗漏，且各目标均被抓取落盘（A 系分片验收）")
    void twoInstancesShardTargetsNoOverlapNoGap() throws Exception {
        long from = System.currentTimeMillis() - 60_000L;
        try (DemoMetricsStub a = new DemoMetricsStub();
             DemoMetricsStub b = new DemoMetricsStub()) {
            String targets = "demo-a@127.0.0.1:" + a.port() + ",demo-b@127.0.0.1:" + b.port();
            ElasticsearchClient es = esClient();

            ConfigurableApplicationContext vi1 = startApp("vi-1", targets);
            ConfigurableApplicationContext vi2 = startApp("vi-2", targets);
            try {
                // 分片互斥：两实例认领集不相交，并集 == 全部目标（无重复不遗漏）
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        vi1.getBean(com.veritas.discovery.TargetRegistry.class).current().size()
                                + vi2.getBean(com.veritas.discovery.TargetRegistry.class)
                                        .current().size() >= 2);
                java.util.Set<String> claimed1 = vi1
                        .getBean(com.veritas.discovery.TargetRegistry.class).current().stream()
                        .map(com.veritas.discovery.MetricTarget::instanceKey)
                        .collect(java.util.stream.Collectors.toSet());
                java.util.Set<String> claimed2 = vi2
                        .getBean(com.veritas.discovery.TargetRegistry.class).current().stream()
                        .map(com.veritas.discovery.MetricTarget::instanceKey)
                        .collect(java.util.stream.Collectors.toSet());
                java.util.Set<String> all = java.util.Set.of(
                        "demo-a|127.0.0.1:" + a.port(), "demo-b|127.0.0.1:" + b.port());
                java.util.Set<String> union = new java.util.HashSet<>(claimed1);
                union.addAll(claimed2);
                assertThat(union).as("认领并集 == 目标全集").isEqualTo(all);
                java.util.Set<String> overlap = new java.util.HashSet<>(claimed1);
                overlap.retainAll(claimed2);
                assertThat(overlap).as("两实例认领互斥（不重复抓取）").isEmpty();

                // 双实例消费组 rebalance 后：两 app 均有 counter_delta 落盘（各自被抓到）
                await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                    assertThat(manualEsSum(es, "demo_requests_total", "counter_delta",
                            "demo-a", from, System.currentTimeMillis() + 60_000L))
                            .as("demo-a 应被某实例抓取并落盘").isGreaterThanOrEqualTo(10.0);
                    assertThat(manualEsSum(es, "demo_requests_total", "counter_delta",
                            "demo-b", from, System.currentTimeMillis() + 60_000L))
                            .as("demo-b 应被某实例抓取并落盘").isGreaterThanOrEqualTo(10.0);
                });
            } finally {
                vi1.close();
                vi2.close();
            }
        }
    }
}
