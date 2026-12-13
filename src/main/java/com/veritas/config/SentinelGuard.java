package com.veritas.config;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.Tracer;

import java.util.function.Supplier;

/**
 * Sentinel 埋点封装（纯 SphU 无全局副作用——规则注册见 {@link SentinelRules}，
 * 单测可零规则构造）：
 * ① {@link #tryAcquire}——入口限流（FlowRule/SystemRule 拒绝 → false，拦截器转 42901）；
 * ② {@link #guarded}——ES 调用熔断埋点（慢调用 RT/异常比例统计经 entry 计时
 * 与 {@link Tracer} 显式上报；熔断打开抛 {@link CircuitOpenException} 由
 * 调用方决定降级路径——query 走实时层 degraded，series 直返 50001）。
 */
public final class SentinelGuard {

    /**
     * ES 查询调用资源名（DegradeRule 挂载点，查询两服务共用）。
     */
    public static final String ES_RESOURCE = "es-query";

    /**
     * 入口准入（try-with-resources 立即 exit，仅取准入判定）。
     */
    public boolean tryAcquire(String resource) {
        try (Entry ignored = SphU.entry(resource)) {
            return true;
        } catch (BlockException e) {
            return false;
        }
    }

    /**
     * 带熔断埋点的调用：entry 计时支撑慢调用 RT 统计；业务异常经 {@link Tracer}
     * 显式上报后原样抛出（计入异常比例）；熔断打开抛 {@link CircuitOpenException}
     * （action 不再执行，半开探测由 timeWindow 控制）。
     */
    public <T> T guarded(String resource, Supplier<T> action) {
        try (Entry entry = SphU.entry(resource)) {
            try {
                return action.get();
            } catch (RuntimeException | Error t) {
                Tracer.trace(t);
                throw t;
            }
        } catch (BlockException e) {
            throw new CircuitOpenException(e);
        }
    }

    /**
     * 熔断打开（BlockException 的降级形态包装，runtime——调用方按各自降级
     * 语义处理：实时层兜底或存储不可用）。
     */
    public static final class CircuitOpenException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public CircuitOpenException(BlockException cause) {
            super("ES 查询熔断保护中: " + cause.getClass().getSimpleName(), cause);
        }
    }
}
