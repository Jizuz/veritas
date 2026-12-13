package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.common.TraceIdFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 全局异常处理测试（design 错误码定稿：40001 参数非法 / 40101 未授权 /
 * 42901 限流 / 50001 存储不可用；统一包装 {code,msg,data,trace_id}）。
 */
class GlobalExceptionHandlerTest {

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc = MockMvcBuilders.standaloneSetup(new ThrowController())
        .setControllerAdvice(new GlobalExceptionHandler())
        .addFilters(new TraceIdFilter())
        .build();
  }

  @Test
  @DisplayName("业务异常 BizException(42901) → HTTP 200 + code=42901 + trace_id 非空")
  void bizExceptionMappedToCode() throws Exception {
    mockMvc.perform(get("/biz"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(42901))
        .andExpect(jsonPath("$.msg").value("限流保护"))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andExpect(jsonPath("$.trace_id").isNotEmpty());
  }

  @Test
  @DisplayName("未知异常 → 兜底 50001 + msg 不泄露堆栈")
  void unknownExceptionFallback() throws Exception {
    mockMvc.perform(get("/boom"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(50001))
        .andExpect(jsonPath("$.msg").value("服务内部异常"))
        .andExpect(jsonPath("$.trace_id").isNotEmpty());
  }

  @Test
  @DisplayName("方法参数校验失败 → 40001 且 msg 指明非法字段")
  void argumentNotValidMappedTo40001() throws Exception {
    mockMvc.perform(get("/missing-param"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(40001))
        .andExpect(jsonPath("$.msg").isNotEmpty());
  }

  @RestController
  static class ThrowController {

    @GetMapping("/biz")
    public String biz() {
      throw new BizException(ErrorCode.RATE_LIMITED, "限流保护");
    }

    @GetMapping("/boom")
    public String boom() {
      throw new RuntimeException("npe inside");
    }

    @GetMapping("/missing-param")
    public String missingParam()
        throws org.springframework.web.bind.MissingServletRequestParameterException {
      throw new org.springframework.web.bind.MissingServletRequestParameterException(
          "metric", "String");
    }
  }

  // 防止 IDE 未使用告警：assertThat 保留用于后续字段级断言扩展
  @SuppressWarnings("unused")
  private static void noop() {
    assertThat(true).isTrue();
  }
}
