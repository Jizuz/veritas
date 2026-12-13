package com.veritas.config;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.config.VeritasProperties;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 静态 Bearer token 校验（任务 17 防护链鉴权项）：
 * {@code veritas.security.token.enabled=false}（默认）→ 纯内网放行；
 * 开启后要求 {@code Authorization: Bearer <token>} 与配置值一致，
 * 缺头/格式错/值不符 → 40101。token 值经 Nacos 加密配置下发，不入仓库。
 */
public final class StaticTokenVerifier implements TokenVerifier {

    private final VeritasProperties properties;

    public StaticTokenVerifier(VeritasProperties properties) {
        this.properties = properties;
    }

    @Override
    public void verify(HttpServletRequest request) {
        VeritasProperties.Security.Token token = properties.getSecurity().getToken();
        if (!token.isEnabled()) {
            return; // 纯内网（默认形态），放行
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw unauthorized("未授权（缺少 Bearer token）");
        }
        String presented = header.substring("Bearer ".length()).trim();
        if (!token.getValue().equals(presented)) {
            throw unauthorized("未授权（token 校验失败）");
        }
    }

    private static BizException unauthorized(String msg) {
        return new BizException(ErrorCode.UNAUTHORIZED, msg);
    }
}
