package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.veritas.compute.MetricSnapshot;
import com.veritas.compute.cost.CostDeriver;
import com.veritas.compute.cost.PriceTable;
import com.veritas.compute.cost.PriceTableProvider;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import com.veritas.store.redis.SnapshotStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 消费序列内联费用派生（llm-cost-derivation「主流程」第 3/4 步 + design「费用派生器在
 * 消费序列内闭环」）：token 样本差值后同批 bulk 追加 cost_llm_total 文档；普通指标单文档；
 * 单价变更下一轮生效不追溯；单价缺失无费用文档且计数。
 */
@ExtendWith(MockitoExtension.class)
class CostPipelineInlineTest {

    private static final String RATES_V1 = "{\"openai\":{\"prompt\":0.002,\"completion\":0.008}}";
    private static final String RATES_V2 = "{\"openai\":{\"prompt\":0.004,\"completion\":0.016}}";

    @Mock
    private SnapshotStore snapshotStore;

    @Mock
    private RealtimeWriter realtimeWriter;

    @Mock
    private EsBulkWriter esBulkWriter;

    @Mock
    private PriceTableProvider tableProvider;

    private VeritasProperties properties;
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private CostDeriver deriver;
    private StorePipeline pipeline;

    @BeforeEach
    void setUp() {
        properties = new VeritasProperties();
        deriver = new CostDeriver(properties, tableProvider, registry);
        pipeline = new StorePipeline(snapshotStore, realtimeWriter, esBulkWriter, deriver);
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(null);
    }

    private ParsedSample tokenSample(long ts, double value) {
        return new ParsedSample("yibot", "10.0.0.1:8080", ts, "yibot_llm_tokens_total",
                Map.of("provider", "openai", "kind", "prompt"), value, SampleKind.COUNTER, "h-tok");
    }

    private List<ParsedSample> offeredSamples() {
        ArgumentCaptor<ParsedSample> captor = ArgumentCaptor.forClass(ParsedSample.class);
        verify(esBulkWriter, org.mockito.Mockito.atLeast(0)).offer(captor.capture(), anyDouble());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("token 增量：源增量文档 + cost_llm_total 费用文档（同批 bulk，值=δ×单价）")
    void tokenDeltaEmitsSourceAndCostDocuments() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);
        when(tableProvider.current()).thenReturn(PriceTable.parse(RATES_V1));

        pipeline.process(tokenSample(1_000L, 200.0));

        List<ParsedSample> offered = offeredSamples();
        assertThat(offered).hasSize(2);
        assertThat(offered.get(0).metric()).isEqualTo("yibot_llm_tokens_total");
        verify(esBulkWriter).offer(any(), org.mockito.ArgumentMatchers.eq(100.0));
        assertThat(offered.get(1).metric()).isEqualTo("cost_llm_total");
        verify(esBulkWriter).offer(any(), org.mockito.ArgumentMatchers.eq(0.2));
    }

    @Test
    @DisplayName("普通指标：仅增量文档，无费用文档")
    void plainMetricEmitsSingleDocument() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);

        ParsedSample plain = new ParsedSample("app", "inst-1", 1_000L, "http_requests_total",
                Map.of("path", "/api"), 150.0, SampleKind.COUNTER, "h-1");
        pipeline.process(plain);

        assertThat(offeredSamples()).hasSize(1);
    }

    @Test
    @DisplayName("单价表变更：下一轮按新单价，历史轮费用不追溯重算")
    void priceChangeNotRetroactive() {
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);
        // 轮1 无快照首采建基线（无增量无费用）；轮2 δ=100 用 V1 价；轮3 δ=100 用 V2 价
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(null)
                .thenReturn(new MetricSnapshot(1_000L, 100.0))
                .thenReturn(new MetricSnapshot(1_030L, 200.0));
        when(tableProvider.current())
                .thenReturn(PriceTable.parse(RATES_V1))
                .thenReturn(PriceTable.parse(RATES_V2));

        pipeline.process(tokenSample(1_000L, 100.0));
        pipeline.process(tokenSample(1_030L, 200.0));
        pipeline.process(tokenSample(1_060L, 300.0));

        // 轮1 首采建基线无文档；轮2：源 δ=100 + 费用 100×0.002=0.2（V1 价）
        // 轮3：源 δ=100 + 费用 100×0.004=0.4（V2 价，历史不重算）
        verify(esBulkWriter, org.mockito.Mockito.times(2)).offer(any(),
                org.mockito.ArgumentMatchers.eq(100.0));
        verify(esBulkWriter).offer(any(), org.mockito.ArgumentMatchers.eq(0.2));
        verify(esBulkWriter).offer(any(), org.mockito.ArgumentMatchers.eq(0.4));
        verify(esBulkWriter, org.mockito.Mockito.times(4)).offer(any(), anyDouble());
    }

    @Test
    @DisplayName("单价缺失：仅源增量文档（费用记 0 不产出）+ 缺失计数，不抛")
    void missingPriceNoCostDocumentAndCounts() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);
        when(tableProvider.current()).thenReturn(PriceTable.parse("{}"));

        pipeline.process(tokenSample(1_000L, 200.0));

        assertThat(offeredSamples()).hasSize(1);
        assertThat(registry.get("veritas_cost_price_missing_total").counter().count())
                .isEqualTo(1.0);
    }
}
