package com.veritas.mq;

import com.veritas.compute.DeltaCalculator;
import com.veritas.compute.DeltaResult;
import com.veritas.compute.MetricSnapshot;
import com.veritas.compute.cost.CostDeriver;

import java.util.OptionalDouble;

import com.veritas.scrape.parser.ParsedSample;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import com.veritas.store.redis.SnapshotStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 消费侧存储序列（design「消费流程设计」核心）：读快照 → DeltaCalculator 差值 →
 * bulk 写 ES（增量文档）→ 刷新实时层（失败仅 WARN 不阻断 ACK）→ 推进快照。
 *
 * <p>同一序列被两条路径复用：MQ 存储消费者（process——失败外抛触发 NACK 重投）
 * 与生产者 fallback 直写（writeDirect——失败不外抛仅 ERROR 日志，由调用方计数观测）。
 * 关键顺序：ES 入队成功才推进快照（offer 被拒 → 外抛 → 快照不推进 → 重投后重算差值）；
 * 乱序/重复（advance=false）整条丢弃（不回退实时层、不动快照）。
 */
public class StorePipeline implements MetricDirectWriter {

    private static final Logger log = LoggerFactory.getLogger(StorePipeline.class);

    private final SnapshotStore snapshotStore;
    private final RealtimeWriter realtimeWriter;
    private final EsBulkWriter esBulkWriter;
    private final CostDeriver costDeriver;

    public StorePipeline(SnapshotStore snapshotStore, RealtimeWriter realtimeWriter,
                         EsBulkWriter esBulkWriter, CostDeriver costDeriver) {
        this.snapshotStore = snapshotStore;
        this.realtimeWriter = realtimeWriter;
        this.esBulkWriter = esBulkWriter;
        this.costDeriver = costDeriver;
    }

    /**
     * 消费序列（失败外抛——由消费者转 NACK 重投）。
     */
    public void process(ParsedSample sample) {
        MetricSnapshot last = snapshotStore.read(sample.app(), sample.instance(),
                sample.metric(), sample.labelsHash());
        DeltaResult result = DeltaCalculator.delta(last, sample);
        if (!result.advance()) {
            // 乱序旧采样 / 重复消费：不写 ES、不推进快照、不回退实时层
            return;
        }
        if (result.hasDelta()) {
            double deltaValue = result.delta().getAsDouble();
            boolean accepted = esBulkWriter.offer(sample, deltaValue);
            if (!accepted) {
                // 背压：队列打满不 ACK，快照保持旧值——重投后重算差值（不丢数据）
                throw new IllegalStateException("ES bulk 队列满（背压），不 ACK 待重投");
            }
            deriveAndOfferCost(sample, deltaValue);
        }
        try {
            realtimeWriter.refresh(sample.app(), sample.metric(), sample.labelsHash(),
                    sample.value());
        } catch (Exception e) {
            log.warn("实时层刷新失败（不阻断 ACK）：{}", e.getMessage());
        }
        snapshotStore.advance(sample.app(), sample.instance(), sample.metric(),
                sample.labelsHash(), new MetricSnapshot(sample.ts(), sample.value()));
    }

    /**
     * fallback 直写（design「双路径降级」：失败不外抛，由生产者计数观测）。
     */
    @Override
    public void writeDirect(ParsedSample sample) {
        try {
            process(sample);
        } catch (Exception e) {
            log.error("fallback 直写失败（低吞吐降级路径，该条丢弃由计数观测）：{}", e.getMessage());
        }
    }

    /**
     * 费用派生内联（llm-cost-derivation「主流程」）：token 增量 → cost_llm_total 同批 bulk；
     * 单价缺失/非 token → 不产出；cost 文档入队被拒与源文档同语义（不 ACK 重投，幂等覆盖
     * 保证对账一致）；无派生器（降级装配）时跳过。
     */
    private void deriveAndOfferCost(ParsedSample sample, double delta) {
        if (costDeriver == null) {
            return;
        }
        OptionalDouble cost = costDeriver.derive(sample, delta);
        if (cost.isEmpty()) {
            return;
        }
        boolean accepted = esBulkWriter.offer(
                costDeriver.toCostSample(sample, cost.getAsDouble()), cost.getAsDouble());
        if (!accepted) {
            throw new IllegalStateException("ES bulk 队列满（费用文档），不 ACK 待重投");
        }
    }
}
