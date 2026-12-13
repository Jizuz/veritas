package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRuleManager;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务 17 限流/熔断红→绿（guard 纯埋点，规则本类注册并清理——无全局副作用）。
 */
class SentinelGuardTest {

    private final SentinelGuard guard = new SentinelGuard();

    @BeforeEach
    @AfterEach
    void cleanRules() {
        FlowRuleManager.loadRules(List.of());
        DegradeRuleManager.loadRules(List.of());
        SystemRuleManager.loadRules(List.of());
    }

    @Test
    @DisplayName("无规则：tryAcquire 放行")
    void noRulesAcquirePasses() {
        assertThat(guard.tryAcquire("t-plain")).isTrue();
    }

    @Test
    @DisplayName("无规则：guarded 直通返回且业务异常原样透传")
    void noRulesGuardedPassesThrough() {
        assertThat(guard.guarded("t-plain", () -> "ok")).isEqualTo("ok");
        IllegalStateException boom = new IllegalStateException("biz");
        assertThatThrownBy(() -> guard.guarded("t-plain", () -> {
            throw boom;
        })).isSameAs(boom);
    }

    @Test
    @DisplayName("限流触发：QPS=1 打满，第二次 tryAcquire false（→ 拦截器 42901）")
    void flowRuleBlocksSecondCall() {
        FlowRule rule = new FlowRule("t-flow-qps1")
                .setCount(1)
                .setGrade(RuleConstant.FLOW_GRADE_QPS);
        FlowRuleManager.loadRules(List.of(rule));

        assertThat(guard.tryAcquire("t-flow-qps1")).isTrue();
        assertThat(guard.tryAcquire("t-flow-qps1")).isFalse();
    }

    @Test
    @DisplayName("熔断打开：异常比例 0.5/minRequest=2，两次异常后第三次不执行 action 直抛 CircuitOpenException")
    void degradeRuleOpensAfterErrors() {
        DegradeRule rule = new DegradeRule(SentinelGuard.ES_RESOURCE + "-unit")
                .setGrade(CircuitBreakerStrategy.ERROR_RATIO.ordinal())
                .setCount(0.5)
                .setMinRequestAmount(2)
                .setStatIntervalMs(10_000)
                .setTimeWindow(10);
        DegradeRuleManager.loadRules(List.of(rule));

        String resource = SentinelGuard.ES_RESOURCE + "-unit";
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            int call = calls.incrementAndGet();
            assertThatThrownBy(() -> guard.guarded(resource, () -> {
                throw new RuntimeException("es-down-" + call);
            })).hasMessageContaining("es-down-");
        }
        // 熔断打开：action 不再执行（计数仍 2），BlockException → CircuitOpenException
        assertThatThrownBy(() -> guard.guarded(resource, () -> "never"))
                .isInstanceOf(SentinelGuard.CircuitOpenException.class);
        assertThat(calls.get()).isEqualTo(2);
    }
}
