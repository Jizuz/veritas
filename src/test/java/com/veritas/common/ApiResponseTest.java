package com.veritas.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 统一响应包装测试（spec metric-query 输出定义：`{code,msg,data,trace_id}`）。
 */
class ApiResponseTest {

  @Test
  @DisplayName("成功包装：code=0 + data + trace_id")
  void successWrapsData() {
    ApiResponse<String> resp = ApiResponse.success("ok-data", "trace-1");

    assertThat(resp.getCode()).isZero();
    assertThat(resp.getMsg()).isEqualTo("success");
    assertThat(resp.getData()).isEqualTo("ok-data");
    assertThat(resp.getTraceId()).isEqualTo("trace-1");
  }

  @Test
  @DisplayName("错误包装：业务错误码 + msg + trace_id + data=null")
  void errorWrapsCode() {
    ApiResponse<Void> resp = ApiResponse.error(40001, "metric 非法", "trace-2");

    assertThat(resp.getCode()).isEqualTo(40001);
    assertThat(resp.getMsg()).isEqualTo("metric 非法");
    assertThat(resp.getData()).isNull();
    assertThat(resp.getTraceId()).isEqualTo("trace-2");
  }
}
