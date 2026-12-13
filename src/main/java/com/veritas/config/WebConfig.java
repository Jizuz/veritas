package com.veritas.config;

import com.veritas.observe.QueryMetrics;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 防护链拦截器装配（任务 17）：/api/** 上先鉴权（401 优先于限流计数）
 * 再限流（42901）；/actuator/** 不拦（内网暴露面另行收敛）。
 * SentinelGuard/TokenVerifier 由 QueryConfig 提供（跨 config 构造注入）；
 * QueryMetrics 由 ObserveConfig 提供（任务 18 拒绝计数）。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final TokenVerifier tokenVerifier;
    private final SentinelGuard sentinelGuard;
    private final QueryMetrics queryMetrics;

    public WebConfig(TokenVerifier tokenVerifier, SentinelGuard sentinelGuard,
                     QueryMetrics queryMetrics) {
        this.tokenVerifier = tokenVerifier;
        this.sentinelGuard = sentinelGuard;
        this.queryMetrics = queryMetrics;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AuthInterceptor(tokenVerifier))
                .addPathPatterns("/api/**");
        registry.addInterceptor(new RateLimitInterceptor(sentinelGuard, queryMetrics))
                .addPathPatterns("/api/**");
    }
}
