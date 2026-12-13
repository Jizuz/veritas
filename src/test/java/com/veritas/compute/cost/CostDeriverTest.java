package com.veritas.compute.cost;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.Map;
import java.util.OptionalDouble;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 费用派生器全场景：token 增量 × 单价（按 kind 分计）、非 token 跳过、total 防双计、
 * 单价缺失计数不报错、热开关、单价表热切换跟随（failover 口径）、对账重算一致。
 */
@ExtendWith(MockitoExtension.class)
class CostDeriverTest {

    private VeritasProperties properties;
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Mock
    private PriceTableProvider tableProvider;

    private CostDeriver deriver;

    @BeforeEach
    void setUp() {
        properties = new VeritasProperties();
        deriver = new CostDeriver(properties, tableProvider, registry);
    }

    private ParsedSample tokenSample(String provider, String kind, double value) {
        return new ParsedSample("yibot", "10.0.0.1:8080", 1_000L, "yibot_llm_tokens_total",
                Map.of("provider", provider, "kind", kind), value, SampleKind.COUNTER, "h-tok");
    }

    private void stubTable(String json) {
        org.mockito.Mockito.when(tableProvider.current()).thenReturn(PriceTable.parse(json));
    }

    @Test
    @DisplayName("token 增量 × 单价：prompt 与 completion 分维度精确计价")
    void tokenDeltaTimesRatePerKind() {
        stubTable("{\"openai\":{\"prompt\":0.002,\"completion\":0.008}}");
        assertThat(deriver.derive(tokenSample("openai", "prompt", 100.0), 100.0))
                .isEqualTo(OptionalDouble.of(0.2));
        assertThat(deriver.derive(tokenSample("openai", "completion", 50.0), 50.0))
                .isEqualTo(OptionalDouble.of(0.4));
    }

    @Test
    @DisplayName("非 token 指标：跳过（empty）")
    void nonTokenMetricSkipped() {
        ParsedSample plain = new ParsedSample("app", "inst", 1L, "http_requests_total",
                Map.of("path", "/api"), 10.0, SampleKind.COUNTER, "h1");
        assertThat(deriver.derive(plain, 10.0)).isEmpty();
    }

    @Test
    @DisplayName("kind=total：跳过（prompt/completion 已分计，防双计口径）")
    void totalKindSkipped() {
        assertThat(deriver.derive(tokenSample("openai", "total", 150.0), 150.0)).isEmpty();
    }

    @Test
    @DisplayName("单价缺失：empty + veritas_cost_price_missing_total 计数，主流程无报错")
    void missingPriceCountsNotError() {
        stubTable("{\"openai\":{\"prompt\":0.002}}");
        OptionalDouble result = deriver.derive(tokenSample("newcomer", "prompt", 100.0), 100.0);
        assertThat(result).isEmpty();
        assertThat(registry.get("veritas_cost_price_missing_total").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("热开关关闭：整体跳过（veritas.cost.enabled=false）")
    void disabledSwitchSkips() {
        properties.getCost().setEnabled(false);
        assertThat(deriver.derive(tokenSample("openai", "prompt", 100.0), 100.0)).isEmpty();
    }

    @Test
    @DisplayName("单价表热切换：新单价立即生效（failover 费用口径自动跟随）")
    void rateUpdateFollowsNewTable() {
        stubTable("{\"openai\":{\"prompt\":0.002}}");
        assertThat(deriver.derive(tokenSample("openai", "prompt", 100.0), 100.0))
                .isEqualTo(OptionalDouble.of(0.2));
        stubTable("{\"openai\":{\"prompt\":0.004}}");
        assertThat(deriver.derive(tokenSample("openai", "prompt", 100.0), 100.0))
                .isEqualTo(OptionalDouble.of(0.4));
    }

    @Test
    @DisplayName("对账：多 provider/kind 批次 Σ费用 = Σ(token 增量 × 当时单价) 重算一致")
    void reconcileBatchEqualsManualRecompute() {
        stubTable(
                "{\"openai\":{\"prompt\":0.002,\"completion\":0.008},"
                        + "\"deepseek\":{\"prompt\":0.001,\"completion\":0.002}}");
        double openaiPromptDelta = 1200.0;
        double openaiCompletionDelta = 800.0;
        double deepseekPromptDelta = 3000.0;
        double deepseekCompletionDelta = 500.0;

        double derived = sumDerive(openaiPromptDelta, openaiCompletionDelta,
                deepseekPromptDelta, deepseekCompletionDelta);
        double expected = openaiPromptDelta * 0.002 + openaiCompletionDelta * 0.008
                + deepseekPromptDelta * 0.001 + deepseekCompletionDelta * 0.002;

        assertThat(derived).isEqualTo(expected);
    }

    @Test
    @DisplayName("费用文档载体：metric 换名 cost_llm_total，labels/幂等键成分保留")
    void costSampleKeepsLabelsAndIdComponents() {
        ParsedSample source = tokenSample("openai", "prompt", 100.0);
        ParsedSample cost = deriver.toCostSample(source, 0.2);
        assertThat(cost.metric()).isEqualTo("cost_llm_total");
        assertThat(cost.labels()).containsEntry("provider", "openai").containsEntry("kind", "prompt");
        assertThat(cost.labelsHash()).isEqualTo(source.labelsHash());
        assertThat(cost.ts()).isEqualTo(source.ts());
        assertThat(cost.app()).isEqualTo(source.app());
        assertThat(cost.kind()).isEqualTo(SampleKind.COUNTER);
    }

    private double sumDerive(double... deltas) {
        double total = 0.0;
        String[][] keys = {{"openai", "prompt"}, {"openai", "completion"},
                {"deepseek", "prompt"}, {"deepseek", "completion"}};
        for (int i = 0; i < deltas.length; i++) {
            OptionalDouble cost = deriver.derive(tokenSample(keys[i][0], keys[i][1], deltas[i]),
                    deltas[i]);
            total += cost.isPresent() ? cost.getAsDouble() : 0.0;
        }
        return total;
    }
}
