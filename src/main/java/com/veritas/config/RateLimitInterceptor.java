package com.veritas.config;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.observe.QueryMetrics;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 查询 API 限流拦截器（/api/**，防护链第二环）：资源 = 请求 URI
 * （/api/metrics/query、/api/metrics/series、/api/events/search），
 * Sentinel FlowRule QPS 阈值配置化（默认 50）——超限 42901（含系统自适应
 * 规则触发的拒绝，同一出口）。
 *
 * <p>任务 18：拒绝经 QueryMetrics 计数（veritas_query_rejected_total{reason}）。
 */
public final class RateLimitInterceptor implements HandlerInterceptor {

    private final SentinelGuard guard;
    private final QueryMetrics queryMetrics;

    public RateLimitInterceptor(SentinelGuard guard) {
        this(guard, QueryMetrics.NOOP);
    }

    public RateLimitInterceptor(SentinelGuard guard, QueryMetrics queryMetrics) {
        this.guard = guard;
        this.queryMetrics = queryMetrics;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!guard.tryAcquire(request.getRequestURI())) {
            queryMetrics.rateLimited();
            throw rateLimited();
        }
        return true;
    }

    private static BizException rateLimited() {
        return new BizException(ErrorCode.RATE_LIMITED, "限流保护（查询 QPS 超限，请稍后重试）");
    }
}
