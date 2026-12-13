package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.veritas.config.SentinelGuard;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.MetricParser;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import com.veritas.store.EsBootstrap;
import com.veritas.store.EsBulkWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.Map;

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
 * 序列查询 ES 集成测试（spec A2 验收）：
 * ① 指标口径 date_histogram 分桶 sum 对拍；② 分位数口径事件明细 percentiles
 * 对拍（API vs 手工 ES percentiles 逐值一致）；③ 索引缺失/未知指标空序列不报错。
 */
class MetricSeriesEsTest {

    private static final DockerImageName ES_IMAGE =
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

    private static final long FROM = 1_740_000_000_000L; // 整分/整 5 分对齐
    private static final long TO = FROM + 300_000L;
    private static final String METRIC = "llm_tokens_total";
    private static final String EVENT_METRIC = "gateway_e2e_request_duration_seconds";

    private static ElasticsearchContainer es;
    private static ElasticsearchClient client;
    private static RestClient restClient;
    private static MetricSeriesService service;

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
        seedMetrics();
        seedEvents();
        service = new MetricSeriesService(client, new VeritasProperties(),
                QueryCache.disabled(), new SentinelGuard());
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

    /**
     * 指标增量文档：桶1（10+20+other500）、桶2（30）。
     */
    private static void seedMetrics() throws Exception {
        VeritasProperties properties = new VeritasProperties();
        properties.getStore().getBulk().setMaxActions(100);
        try (EsBulkWriter writer = new EsBulkWriter(properties, client,
                new SimpleMeterRegistry())) {
            writer.offer(sample("demo", FROM + 1_000, "openai", 10.0), 10.0);
            writer.offer(sample("demo", FROM + 2_000, "openai", 20.0), 20.0);
            writer.offer(sample("other", FROM + 5_000, "anthropic", 500.0), 500.0);
            writer.offer(sample("demo", FROM + 61_000, "openai", 30.0), 30.0);
        }
        client.indices().refresh(r -> r.index("_all"));
    }

    /**
     * 事件明细：50 个 duration 1..100（p50/p99 由手工 percentiles 对拍收敛）。
     */
    private static void seedEvents() throws Exception {
        for (int i = 1; i <= 50; i++) {
            final int v = i;
            long ts = FROM + 1_000 + v;
            client.index(idx -> idx.index("mon-request-20260101").id("evt-" + v)
                    .document(Map.of("ts", ts, "duration_ms", (double) v, "trace_id", "t-" + v)));
        }
        client.indices().refresh(r -> r.index("mon-request-*"));
    }

    private static ParsedSample sample(String app, long ts, String provider, double value) {
        Map<String, String> labels = Map.of("provider", provider);
        return new ParsedSample(app, "instance-" + app, ts, METRIC, labels, value,
                SampleKind.COUNTER, MetricParser.labelsHashOf(labels));
    }

    private static MetricSeriesResult series(Interval interval, Percentile percentile,
                                             Map<String, String> labels, String app, long from, long to) {
        return service.series(new MetricSeriesRequest(
                percentile == null ? METRIC : EVENT_METRIC, from, to, interval,
                labels == null ? Map.of() : labels, app, percentile));
    }

    @Test
    @DisplayName("指标口径 1m 分桶 sum：对拍 [{10+20+500},{30}]，interval 回显 1m")
    void oneMinuteBuckets() {
        MetricSeriesResult result = series(Interval.MIN_1, null, null, null, FROM, TO);
        assertThat(result.interval()).isEqualTo("1m");
        assertThat(result.points()).hasSize(2);
        assertThat(result.points().get(0).ts()).isEqualTo(FROM);
        assertThat(result.points().get(0).value()).isEqualTo(530.0);
        assertThat(result.points().get(1).ts()).isEqualTo(FROM + 60_000);
        assertThat(result.points().get(1).value()).isEqualTo(30.0);
    }

    @Test
    @DisplayName("指标口径 5m 分桶：两桶收敛为单桶 sum=560")
    void fiveMinuteBuckets() {
        MetricSeriesResult result = series(Interval.MIN_5, null, null, null, FROM, TO);
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).ts()).isEqualTo(FROM);
        assertThat(result.points().get(0).value()).isEqualTo(560.0);
    }

    @Test
    @DisplayName("指标口径过滤：app=demo 收敛（排除 other 500）")
    void appFilterConverges() {
        MetricSeriesResult result = series(Interval.MIN_1, null, Map.of("provider", "openai"),
                "demo", FROM, TO);
        assertThat(result.points()).extracting(SeriesPoint::value)
                .containsExactly(30.0, 30.0);
    }

    @Test
    @DisplayName("A2 对拍 p99：API 分位数口径 vs 手工 ES percentiles 逐值一致")
    void percentileP99Parity() throws Exception {
        double manual = manualPercentile(99.0);
        MetricSeriesResult result = series(Interval.MIN_5, Percentile.P99, null, null, FROM, TO);
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).value()).isEqualTo(manual);
    }

    @Test
    @DisplayName("A2 对拍 p50：同引擎同窗口逐值一致")
    void percentileP50Parity() throws Exception {
        double manual = manualPercentile(50.0);
        MetricSeriesResult result = series(Interval.MIN_5, Percentile.P50, null, null, FROM, TO);
        assertThat(result.points()).hasSize(1);
        assertThat(result.points().get(0).value()).isEqualTo(manual);
    }

    @Test
    @DisplayName("事件索引不存在（mon-tool-*）：points 空不报错")
    void missingEventIndexEmptyPoints() {
        MetricSeriesResult result = service.series(new MetricSeriesRequest(
                "gateway_tool_call_duration_seconds", FROM, TO, Interval.MIN_1,
                Map.of(), null, Percentile.P99));
        assertThat(result.points()).isEmpty();
    }

    @Test
    @DisplayName("未知指标：points 空正常返回")
    void unknownMetricEmptyPoints() {
        MetricSeriesResult result = service.series(new MetricSeriesRequest(
                "no_such_metric", FROM, TO, Interval.MIN_1, Map.of(), null, null));
        assertThat(result.points()).isEmpty();
    }

    /**
     * 手工对拍基准：直接对事件索引做同窗口 percentiles 聚合（A2 脚本语义）。
     */
    private double manualPercentile(double percent) throws Exception {
        Aggregate agg = client.search(s -> s.index("mon-request-*").size(0)
                        .query(q -> q.range(r -> r.field("ts")
                                .gte(co.elastic.clients.json.JsonData.of(FROM))
                                .lte(co.elastic.clients.json.JsonData.of(TO))))
                        .aggregations("v", a -> a.percentiles(
                                p -> p.field("duration_ms").percents(java.util.List.of(percent)))),
                Object.class).aggregations().get("v");
        Map<String, String> keyed = agg.tdigestPercentiles().values().keyed();
        return Double.parseDouble(keyed.values().iterator().next());
    }
}
