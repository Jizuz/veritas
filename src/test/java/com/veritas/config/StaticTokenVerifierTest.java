package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.veritas.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 任务 17 鉴权红→绿：静态 Bearer token 两态（默认关放行 / 开启校验 40101）。
 */
class StaticTokenVerifierTest {

    private static VeritasProperties props(boolean enabled, String token) {
        VeritasProperties properties = new VeritasProperties();
        properties.getSecurity().getToken().setEnabled(enabled);
        properties.getSecurity().getToken().setValue(token);
        return properties;
    }

    private static MockHttpServletRequest request(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/metrics/query");
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }

    @Test
    @DisplayName("token 关闭（默认）：任意请求放行（纯内网）")
    void disabledPassesAll() {
        StaticTokenVerifier verifier = new StaticTokenVerifier(props(false, "secret"));
        assertThatCode(() -> verifier.verify(request(null))).doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify(request("Bearer anything")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("token 开启 + 正确 Bearer：放行")
    void correctBearerPasses() {
        StaticTokenVerifier verifier = new StaticTokenVerifier(props(true, "secret"));
        assertThatCode(() -> verifier.verify(request("Bearer secret")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("token 开启 + 缺头：40101")
    void missingHeaderRejected() {
        StaticTokenVerifier verifier = new StaticTokenVerifier(props(true, "secret"));
        assertThatThrownBy(() -> verifier.verify(request(null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未授权")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(40101);
    }

    @Test
    @DisplayName("token 开启 + 错误值：40101")
    void wrongTokenRejected() {
        StaticTokenVerifier verifier = new StaticTokenVerifier(props(true, "secret"));
        assertThatThrownBy(() -> verifier.verify(request("Bearer wrong")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(40101);
    }

    @Test
    @DisplayName("token 开启 + 非 Bearer 格式：40101")
    void nonBearerSchemeRejected() {
        StaticTokenVerifier verifier = new StaticTokenVerifier(props(true, "secret"));
        assertThatThrownBy(() -> verifier.verify(request("Basic dXNlcjpwYXNz")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(40101);
    }
}
