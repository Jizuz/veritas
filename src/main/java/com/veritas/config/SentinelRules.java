package com.veritas.config;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import com.alibaba.csp.sentinel.slots.system.SystemRuleManager;
import com.veritas.config.VeritasProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Sentinel 规则注册（design 限流熔断降级；阈值全部配置化 → Nacos 热调）：
 * ① FlowRule：三个查询 API 资源，QPS = veritas.query.qps-threshold（默认 50）；
 * ② DegradeRule：es-query 资源，慢调用比例（RT&gt;1s）+ 异常比例双规则，
 * 打开期间 guarded 调用直落降级路径，timeWindow 后半开探测切回；
 * ③ SystemRule：系统自适应（CPU 阈值默认启用，Load/线程数配置可开——
 * 跨环境安全默认关，资源在 tryAcquire/guarded 统一生效）。
 */
public final class SentinelRules {

    /**
     * 查询 API 限流资源（与 RateLimitInterceptor 的 URI 资源对齐）。
     */
    public static final List<String> FLOW_RESOURCES =
            List.of("/api/metrics/query", "/api/metrics/series", "/api/events/search");

    private SentinelRules() {
    }

    /**
     * 按配置注册全量规则（幂等——loadRules 全量覆盖）。
     */
    public static void register(VeritasProperties.Query props) {
        List<FlowRule> flowRules = new ArrayList<>();
        for (String resource : FLOW_RESOURCES) {
            flowRules.add(flowRule(resource, props.getQpsThreshold()));
        }
        FlowRuleManager.loadRules(flowRules);

        DegradeRuleManager.loadRules(List.of(
                slowCallRule(props.getCircuit()),
                errorRatioRule(props.getCircuit())));

        SystemRuleManager.loadRules(List.of(systemRule(props.getSystemGuard())));
    }

    private static FlowRule flowRule(String resource, int qps) {
        return new FlowRule(resource)
                .setCount(qps)
                .setGrade(RuleConstant.FLOW_GRADE_QPS);
    }

    /**
     * 慢调用比例（1.8.8 语义：count = 慢调用 RT 阈值 ms，slowRatioThreshold = 比例）。
     */
    private static DegradeRule slowCallRule(VeritasProperties.Circuit circuit) {
        return new DegradeRule(SentinelGuard.ES_RESOURCE)
                .setGrade(CircuitBreakerStrategy.SLOW_REQUEST_RATIO.ordinal())
                .setCount(circuit.getMaxRt().toMillis())
                .setSlowRatioThreshold(circuit.getSlowRatio())
                .setMinRequestAmount(circuit.getMinRequests())
                .setStatIntervalMs((int) circuit.getStatWindow().toMillis())
                .setTimeWindow((int) circuit.getTimeWindow().toSeconds());
    }

    private static DegradeRule errorRatioRule(VeritasProperties.Circuit circuit) {
        return new DegradeRule(SentinelGuard.ES_RESOURCE)
                .setGrade(CircuitBreakerStrategy.ERROR_RATIO.ordinal())
                .setCount(circuit.getErrorRatio())
                .setMinRequestAmount(circuit.getMinRequests())
                .setStatIntervalMs((int) circuit.getStatWindow().toMillis())
                .setTimeWindow((int) circuit.getTimeWindow().toSeconds());
    }

    /**
     * 系统自适应（CPU 默认启用；Load/线程数负值不启用——跨环境安全默认）。
     */
    private static SystemRule systemRule(VeritasProperties.SystemGuard guard) {
        SystemRule rule = new SystemRule();
        rule.setHighestCpuUsage(guard.getCpu());
        if (guard.getHighestSystemLoad() >= 0) {
            rule.setHighestSystemLoad(guard.getHighestSystemLoad());
        }
        if (guard.getMaxThread() >= 0) {
            rule.setMaxThread(guard.getMaxThread());
        }
        return rule;
    }
}
