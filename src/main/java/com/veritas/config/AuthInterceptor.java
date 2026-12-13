package com.veritas.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 鉴权拦截器（/api/**，防护链第一环）：preHandle 委托 {@link TokenVerifier}
 * 校验（起步静态 token；OIDC 就绪后替换实现类即可，拦截器零改动）。
 * 异常经 DispatcherServlet → 全局包装 → 40101 统一错误响应。
 */
public final class AuthInterceptor implements HandlerInterceptor {

    private final TokenVerifier verifier;

    public AuthInterceptor(TokenVerifier verifier) {
        this.verifier = verifier;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        verifier.verify(request);
        return true;
    }
}
