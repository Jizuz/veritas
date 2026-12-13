package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.veritas.store.EsBootstrap;

import java.time.Duration;
import java.util.LinkedHashMap;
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
 * 事件明细检索 ES 集成测试（spec event-detail-search 验收用例）：
 * 维度过滤（tool + error_type + 时间窗）命中正确；trace_id 反查命中同链路
 * 事件（请求域/工具域分别串联）；分页信息正确；索引缺失正常空返回。
 */
class EventSearchEsTest {

    private static final DockerImageName ES_IMAGE =
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 300_000L;
    /**
     * tool 域文档数：web 20 + error 5 + chain 3。
     */
    private static final int TOOL_TOTAL = 28;

    private static ElasticsearchContainer es;
    private static ElasticsearchClient client;
    private static RestClient restClient;
    private static EventSearchService service;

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
        createEventIndex("mon-tool-20260101");
        createEventIndex("mon-request-20260101");
        seedToolEvents();
        seedRequestEvents();
        service = new EventSearchService(client);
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
     * 建事件索引显式 mapping（模拟写入方——后续变更——将交付的索引结构约定：
     * 检索字段 keyword 精确匹配 + ts/duration 数值；不建 mapping 时字符串落入
     * text 分词，trace_id term 精确反查将失效）。
     */
    private static void createEventIndex(String index) throws Exception {
        client.indices().create(c -> c.index(index).mappings(m -> m
                .properties("ts", p -> p.long_(l -> l))
                .properties("trace_id", p -> p.keyword(k -> k))
                .properties("tool", p -> p.keyword(k -> k))
                .properties("error_type", p -> p.keyword(k -> k))
                .properties("result", p -> p.keyword(k -> k))
                .properties("duration_ms", p -> p.double_(d -> d))));
    }

    /**
     * tool 域事件：web_search 20 条（result=ok）+ search_error 5 条
     * （error_type=timeout）+ chain-1 链路 3 条（retriever，窗口尾部）。
     */
    private static void seedToolEvents() throws Exception {
        for (int i = 1; i <= 20; i++) {
            indexEvent("mon-tool-20260101", "web-" + i, FROM + i * 1_000L, "web-" + i,
                    "web_search", null, 100.0 * i);
        }
        for (int i = 1; i <= 5; i++) {
            indexEvent("mon-tool-20260101", "err-" + i, FROM + i * 1_000L + 50L, "err-" + i,
                    "search_error", "timeout", 500.0);
        }
        for (int i = 0; i < 3; i++) {
            indexEvent("mon-tool-20260101", "chain-tool-" + i, FROM + 100_000L + i * 1_000L,
                    "chain-1", "retriever", "upstream_error", 300.0 + i);
        }
    }

    /**
     * request 域事件：chain-1 同链路 3 条（请求 → 工具 → LLM 串联的请求侧投影）。
     */
    private static void seedRequestEvents() throws Exception {
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("ts", FROM + 99_000L + idx * 500L);
            doc.put("trace_id", "chain-1");
            doc.put("duration_ms", 800.0 + idx);
            doc.put("result", "error");
            client.index(request -> request.index("mon-request-20260101")
                    .id("chain-req-" + idx).document(doc));
        }
        client.indices().refresh(r -> r.index("_all"));
    }

    private static void indexEvent(String index, String id, long ts, String traceId,
                                   String tool, String errorType, double durationMs) throws Exception {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("ts", ts);
        doc.put("trace_id", traceId);
        doc.put("tool", tool);
        if (errorType != null) {
            doc.put("error_type", errorType);
        }
        doc.put("duration_ms", durationMs);
        client.index(idx -> idx.index(index).id(id).document(doc));
    }

    private EventSearchResult search(EventDomain domain, String traceId,
                                     Map<String, String> dims, int page, int size) throws Exception {
        return service.search(new EventSearchRequest(domain, FROM, TO, traceId,
                dims == null ? Map.of() : dims, page, size));
    }

    @Test
    @DisplayName("维度过滤：tool=web_search 命中 20 且 items 全部匹配")
    void toolFilterHits() throws Exception {
        EventSearchResult result = search(EventDomain.TOOL, null,
                Map.of("tool", "web_search"), 1, 100);
        assertThat(result.total()).isEqualTo(20);
        assertThat(result.items()).hasSize(20);
        assertThat(result.items()).allSatisfy(
                item -> assertThat(item.get("tool")).isEqualTo("web_search"));
    }

    @Test
    @DisplayName("维度组合过滤：tool+error_type 收敛 5 条 timeout 样本")
    void toolAndErrorTypeFilterConverges() throws Exception {
        EventSearchResult result = search(EventDomain.TOOL, null,
                Map.of("tool", "search_error", "error_type", "timeout"), 1, 100);
        assertThat(result.total()).isEqualTo(5);
        assertThat(result.items()).allSatisfy(item -> {
            assertThat(item.get("error_type")).isEqualTo("timeout");
            assertThat(item.get("duration_ms")).isEqualTo(500.0);
        });
    }

    @Test
    @DisplayName("trace_id 反查（tool 域）：命中 chain-1 链路 3 条工具事件")
    void traceIdReverseLookupTool() throws Exception {
        EventSearchResult result = search(EventDomain.TOOL, "chain-1", null, 1, 20);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.items()).extracting(item -> item.get("trace_id"))
                .containsOnly("chain-1");
    }

    @Test
    @DisplayName("trace_id 反查（request 域）：同链路请求侧事件独立命中（三向关联入口）")
    void traceIdReverseLookupRequest() throws Exception {
        EventSearchResult result = search(EventDomain.REQUEST, "chain-1", null, 1, 20);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.items()).extracting(item -> item.get("result"))
                .containsOnly("error");
    }

    @Test
    @DisplayName("分页：page=2/size=10 → items 10 + total 28 + ts 倒序")
    void paginationAndDescOrder() throws Exception {
        EventSearchResult result = search(EventDomain.TOOL, null, null, 2, 10);
        assertThat(result.total()).isEqualTo(TOOL_TOTAL);
        assertThat(result.items()).hasSize(10);
        for (int i = 1; i < result.items().size(); i++) {
            long prev = ((Number) result.items().get(i - 1).get("ts")).longValue();
            long curr = ((Number) result.items().get(i).get("ts")).longValue();
            assertThat(prev).isGreaterThanOrEqualTo(curr);
        }
    }

    @Test
    @DisplayName("索引不存在（feedback 域）：total=0 + items 空不报错")
    void missingIndexEmptyResult() throws Exception {
        EventSearchResult result = search(EventDomain.FEEDBACK, null, null, 1, 20);
        assertThat(result.total()).isZero();
        assertThat(result.items()).isEmpty();
    }

    @Test
    @DisplayName("时间窗收窄：尾部窗口只命中 chain 链路事件")
    void narrowedWindowFilters() throws Exception {
        EventSearchResult result = service.search(new EventSearchRequest(
                EventDomain.TOOL, FROM + 99_000L, TO, null, Map.of(), 1, 20));
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.items()).extracting(item -> item.get("trace_id"))
                .containsOnly("chain-1");
    }
}
