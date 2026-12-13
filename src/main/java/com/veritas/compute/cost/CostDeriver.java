package com.veritas.compute.cost;

import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 费用派生器（llm-cost-derivation「主流程」）：token 区间增量 × 当前生效单价 →
 * 费用增量（cost_llm_total）。纯计算 + 观测，不碰存储（由消费序列内联调用 EsBulkWriter）。
 *
 * <p>口径选择：kind=total 跳过（prompt+completion 已分计，防双计）；provider 单价缺失
 * → 费用记 0（不产出文档）+ 累加 {@code veritas_cost_price_missing_total{provider}}；
 * {@code veritas.cost.enabled=false} 整体跳过（热开关每条读取）。
 */
public class CostDeriver {

    /**
     * 费用指标名（与采集指标同口径写入快照层）。
     */
    public static final String COST_METRIC = "cost_llm_total";

    private static final String TOKEN_METRIC_SUFFIX = "_tokens_total";
    private static final String MISSING_COUNTER = "veritas_cost_price_missing_total";

    private final VeritasProperties properties;
    private final PriceTableProvider tableProvider;
    private final MeterRegistry registry;
    private final Map<String, Counter> missingCounters = new ConcurrentHashMap<>();

    public CostDeriver(VeritasProperties properties, PriceTableProvider tableProvider,
                       MeterRegistry registry) {
        this.properties = properties;
        this.tableProvider = tableProvider;
        this.registry = registry;
    }

    /**
     * 派生费用增量：非 token 指标 / total kind / 禁用 / 单价缺失 → empty。
     */
    public OptionalDouble derive(ParsedSample sample, double delta) {
        if (sample == null || delta <= 0 || !properties.getCost().isEnabled()) {
            return OptionalDouble.empty();
        }
        if (!sample.metric().endsWith(TOKEN_METRIC_SUFFIX)) {
            return OptionalDouble.empty();
        }
        Map<String, String> labels = sample.labels();
        String kind = labels.get("kind");
        if (!"prompt".equals(kind) && !"completion".equals(kind)) {
            return OptionalDouble.empty();
        }
        String provider = labels.get("provider");
        if (provider == null || provider.isBlank()) {
            return OptionalDouble.empty();
        }
        OptionalDouble rate = tableProvider.current().rateFor(provider, kind);
        if (rate.isEmpty()) {
            missingCounter(provider).increment();
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(delta * rate.getAsDouble());
    }

    /**
     * 构造费用文档载体（metric 换名，labels 保留 provider/kind 供聚合查询，幂等键成分不变）。
     */
    public ParsedSample toCostSample(ParsedSample source, double costDelta) {
        return new ParsedSample(source.app(), source.instance(), source.ts(), COST_METRIC,
                source.labels(), costDelta, SampleKind.COUNTER, source.labelsHash());
    }

    private Counter missingCounter(String provider) {
        return missingCounters.computeIfAbsent(provider,
                p -> Counter.builder(MISSING_COUNTER).tag("provider", p).register(registry));
    }
}
