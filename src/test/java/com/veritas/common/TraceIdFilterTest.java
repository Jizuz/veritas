package com.veritas.common;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * TraceIdFilter 测试（spec：trace 上下文请求头自动透传，响应包装携带 trace_id）：
 * 入站带 X-Request-Id → 透传；不带 → 生成；出站响应头回写；MDC 用后清理。
 */
class TraceIdFilterTest {

  private final TraceIdFilter filter = new TraceIdFilter();

  @AfterEach
  void cleanMdc() {
    org.slf4j.MDC.clear();
  }

  @Test
  @DisplayName("无 X-Request-Id 请求 → 生成 trace_id 写 MDC 并回写响应头")
  void generatesTraceIdWhenAbsent() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilterInternal(request, response, chainCapturingMdc());

    assertThat(MDC.get("trace_id")).isNull(); // 请求结束后已清理
    assertThat(response.getHeader("X-Request-Id")).isNotBlank();
  }

  @Test
  @DisplayName("带 X-Request-Id 请求 → 原值透传（MDC + 响应头一致）")
  void passesThroughExistingTraceId() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("X-Request-Id", "trace-abc-123");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilterInternal(request, response, chainCapturingMdc());

    assertThat(response.getHeader("X-Request-Id")).isEqualTo("trace-abc-123");
  }

  @Test
  @DisplayName("filter 链执行期间 MDC 已注入 trace_id（供日志与响应包装取用）")
  void mdcPopulatedDuringChain() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("X-Request-Id", "trace-xyz");
    MockHttpServletResponse response = new MockHttpServletResponse();

    String[] captured = new String[1];
    FilterChain chain = (req, res) -> captured[0] = MDC.get("trace_id");
    filter.doFilterInternal(request, response, chain);

    assertThat(captured[0]).isEqualTo("trace-xyz");
  }

  private FilterChain chainCapturingMdc() {
    return (req, res) -> assertThat(MDC.get("trace_id")).isNotBlank();
  }
}
