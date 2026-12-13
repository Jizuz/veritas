package com.veritas.config;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 鉴权校验器（design 安全面：起步静态 Bearer token，形态预留 OIDC）：
 * 校验失败抛 {@code BizException 40101}。后续用户中心 OIDC 就绪时提供新实现
 * 替换静态 token（拦截器与校验器解耦——接口形态即预留点）。
 */
public interface TokenVerifier {

    /**
     * 校验请求凭证；未通过抛 40101（调用点为 /api/** 拦截器，异常经全局
     * 包装返回统一错误响应）。
     */
    void verify(HttpServletRequest request);
}
