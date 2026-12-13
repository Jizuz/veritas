package com.veritas.common;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 统一响应包装（spec metric-query 输出定义，对齐平台惯例）：
 * `{code, msg, data, trace_id}`——data 新增字段向后兼容，错误码只增不改义。
 */
public class ApiResponse<T> {

  private final int code;
  private final String msg;
  private final T data;

  @JsonProperty("trace_id")
  private final String traceId;

  private ApiResponse(int code, String msg, T data, String traceId) {
    this.code = code;
    this.msg = msg;
    this.data = data;
    this.traceId = traceId;
  }

  public static <T> ApiResponse<T> success(T data, String traceId) {
    return new ApiResponse<>(ErrorCode.OK.code(), "success", data, traceId);
  }

  public static ApiResponse<Void> error(int code, String msg, String traceId) {
    return new ApiResponse<>(code, msg, null, traceId);
  }

  public int getCode() {
    return code;
  }

  public String getMsg() {
    return msg;
  }

  public T getData() {
    return data;
  }

  public String getTraceId() {
    return traceId;
  }
}
