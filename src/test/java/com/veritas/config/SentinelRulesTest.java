package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import com.alibaba.csp.sentinel.slots.system.SystemRuleManager;
import com.veritas.config.VeritasProperties;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务 17 规则注册红→绿：Flow/Degrade/System 三组规则按配置注册
 * （阈值配置化——改配置不改代码；注册幂等全量覆盖）。
 */
class SentinelRulesTest {

    @AfterEach
    void cleanRules() {
        FlowRuleManager.loadRules(List.of());
        DegradeRuleManager.loadRules(List.of());
        SystemRuleManager.loadRules(List.of());
    }

    @Test
    @DisplayName("注册：三个查询 API FlowRule（QPS=配置值）+ es-query 双 DegradeRule + SystemRule")
    void registersAllRulesFromProperties() {
        VeritasProperties properties = new VeritasProperties();
        properties.getQuery().setQpsThreshold(42);
        properties.getQuery().getCircuit().setMaxRt(java.time.Duration.ofMillis(2500));
        properties.getQuery().getCircuit().setSlowRatio(0.6);
        properties.getQuery().getCircuit().setErrorRatio(0.3);
        properties.getQuery().getCircuit().setMinRequests(9);
        properties.getQuery().getSystemGuard().setCpu(0.9);

        SentinelRules.register(properties.getQuery());

        List<FlowRule> flowRules = FlowRuleManager.getRules();
        assertThat(flowRules).extracting(FlowRule::getResource)
                .containsExactlyInAnyOrderElementsOf(SentinelRules.FLOW_RESOURCES);
        assertThat(flowRules).allSatisfy(r -> {
            assertThat(r.getCount()).isEqualTo(42);
            assertThat(r.getGrade()).isEqualTo(RuleConstant.FLOW_GRADE_QPS);
        });

        List<com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule> degradeRules =
                DegradeRuleManager.getRules();
        assertThat(degradeRules)
                .filteredOn(r -> SentinelGuard.ES_RESOURCE.equals(r.getResource()))
                .extracting(r -> r.getGrade())
                .containsExactlyInAnyOrder(
                        CircuitBreakerStrategy.SLOW_REQUEST_RATIO.ordinal(),
                        CircuitBreakerStrategy.ERROR_RATIO.ordinal());
        assertThat(degradeRules)
                .filteredOn(r -> SentinelGuard.ES_RESOURCE.equals(r.getResource())
                        && r.getGrade() == CircuitBreakerStrategy.ERROR_RATIO.ordinal())
                .allSatisfy(r -> {
                    assertThat(r.getCount()).isEqualTo(0.3);
                    assertThat(r.getMinRequestAmount()).isEqualTo(9);
                });
        assertThat(degradeRules)
                .filteredOn(r -> SentinelGuard.ES_RESOURCE.equals(r.getResource())
                        && r.getGrade() == CircuitBreakerStrategy.SLOW_REQUEST_RATIO.ordinal())
                .allSatisfy(r -> {
                    // 1.8.8 语义：count = 慢调用 RT 阈值（ms），slowRatioThreshold = 比例
                    assertThat(r.getCount()).isEqualTo(2500);
                    assertThat(r.getSlowRatioThreshold()).isEqualTo(0.6);
                });

        List<SystemRule> systemRules = SystemRuleManager.getRules();
        assertThat(systemRules).hasSize(1);
        assertThat(systemRules.get(0).getHighestCpuUsage()).isEqualTo(0.9);
    }

    @Test
    @DisplayName("注册幂等：重复 loadRules 全量覆盖不叠加")
    void registerIsIdempotent() {
        VeritasProperties.Query props = new VeritasProperties().getQuery();
        SentinelRules.register(props);
        SentinelRules.register(props);

        assertThat(FlowRuleManager.getRules()).hasSize(SentinelRules.FLOW_RESOURCES.size());
    }
}
