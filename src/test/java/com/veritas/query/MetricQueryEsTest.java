package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.MetricParser;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import com.veritas.store.EsBootstrap;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.Map;
import java.util.OptionalDouble;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 聚合查询 ES 集成测试（spec 验收「counter 区间聚合与手工对拍一致」）：
 * 真容器 + 模板 + bulk 写样本 → sum/avg/max/count 对拍（label 过滤 / app 过滤 /
 * 时间窗 / metric 维度各自正确收敛）；指标不存在 null 空返回。
 */
class MetricQueryEsTest {

    private static final DockerImageName ES_IMAGE =
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;
    private static final String METRIC = "llm_tokens_total";

    private static ElasticsearchContainer es;
    private static ElasticsearchClient client;
    private static RestClient restClient;
    private static MetricQueryService service;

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
        seed();
        service = new MetricQueryService(client, new EmptyRealtime(),
                new VeritasProperties(), QueryCache.disabled(), new SentinelGuard());
    }

    @AfterAll
    static void stopEs() throws Exception {
        if (restClient != null) {
            restClient.close();
        }
        if (es != null) {
            es.stop();
        }
    }

    private static void seed() throws Exception {
        VeritasProperties properties = new VeritasProperties();
        properties.getStore().getBulk().setMaxActions(100);
        try (EsBulkWriter writer = new EsBulkWriter(properties, client,
                new SimpleMeterRegistry())) {
            writer.offer(sample("demo", FROM, "openai", 2.0), 2.0);
            writer.offer(sample("demo", FROM + 1_000, "openai", 3.0), 3.0);
            writer.offer(sample("demo", FROM + 2_000, "anthropic", 5.0), 5.0);
            writer.offer(sample("other", FROM + 3_000, "openai", 100.0), 100.0);
            writer.offer(sample("demo", TO + 10_000, "openai", 7.0), 7.0);
            writer.offer(new ParsedSample("demo", "i1", FROM + 1_000, "other_metric",
                    Map.of(), 1.0, SampleKind.GAUGE,
                    MetricParser.labelsHashOf(Map.of())), 1.0);
        }
        client.indices().refresh(r -> r.index("_all"));
    }

    private static ParsedSample sample(String app, long ts, String provider, double value) {
        Map<String, String> labels = Map.of("provider", provider);
        return new ParsedSample(app, "instance-" + app, ts, METRIC, labels, value,
                SampleKind.COUNTER, MetricParser.labelsHashOf(labels));
    }

    private static MetricQueryResult query(Agg agg, Map<String, String> labels, String app,
                                           long from, long to) {
        return service.aggregate(
                new MetricQueryRequest(METRIC, from, to, agg, labels, app, false));
    }

    @Test
    @DisplayName("sum + provider 过滤：窗内同 provider 增量求和（对拍 105.0）")
    void sumWithProviderFilter() {
        MetricQueryResult result = query(Agg.SUM, Map.of("provider", "openai"), null, FROM, TO);
        assertThat(result.value()).isEqualTo(105.0); // 2 + 3 + 100（other app 未排除）
        assertThat(result.degraded()).isFalse();
    }

    @Test
    @DisplayName("sum + app 保留键：app=demo 收敛到单应用（对拍 5.0）")
    void sumWithAppFilter() {
        assertThat(query(Agg.SUM, Map.of("provider", "openai"), "demo", FROM, TO).value())
                .isEqualTo(5.0); // 2 + 3
    }

    @Test
    @DisplayName("avg/max：对拍 2.5 / 3.0（app=demo + provider=openai）")
    void avgAndMax() {
        Map<String, String> labels = Map.of("provider", "openai");
        assertThat(query(Agg.AVG, labels, "demo", FROM, TO).value()).isEqualTo(2.5);
        assertThat(query(Agg.MAX, labels, "demo", FROM, TO).value()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("count：窗内 app=demo 文档数（对拍 3.0）")
    void count() {
        assertThat(query(Agg.COUNT, Map.of(), "demo", FROM, TO).value()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("时间窗收紧：from 后移排除早期文档（对拍 100.0）")
    void tightenedWindow() {
        assertThat(query(Agg.SUM, Map.of("provider", "openai"), null, FROM + 2_500, TO).value())
                .isEqualTo(100.0);
    }

    @Test
    @DisplayName("metric 维度隔离：other_metric 不混入")
    void metricIsolation() {
        MetricQueryResult result = service.aggregate(new MetricQueryRequest(
                "other_metric", FROM, TO, Agg.SUM, Map.of(), null, false));
        assertThat(result.value()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("不存在的指标：value=null 正常空返回")
    void unknownMetricNull() {
        MetricQueryResult result = service.aggregate(new MetricQueryRequest(
                "no_such_metric", FROM, TO, Agg.SUM, Map.of(), null, false));
        assertThat(result.value()).isNull();
        assertThat(result.degraded()).isFalse();
    }

    /**
     * 空实时层桩（集成测试聚焦 ES 口径；实时层降级链由单测覆盖）。
     */
    private static final class EmptyRealtime implements RealtimeWriter {

        @Override
        public void refresh(String app, String metric, String labelsHash, double value) {
        }

        @Override
        public OptionalDouble read(String app, String metric, String labelsHash) {
            return OptionalDouble.empty();
        }
    }
}
