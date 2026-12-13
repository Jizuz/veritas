package com.veritas.common;

/**
 * 业务错误码（design 定稿，只增不改义）：
 * 0 成功 / 40001 参数非法 / 40101 未授权 / 42901 限流保护 / 50001 存储不可用（服务内部异常兜底）。
 */
public enum ErrorCode {

  OK(0, "success"),
  BAD_PARAM(40001, "参数非法"),
  UNAUTHORIZED(40101, "未授权"),
  RATE_LIMITED(42901, "限流保护"),
  STORE_UNAVAILABLE(50001, "存储不可用"),
  INTERNAL_ERROR(50001, "服务内部异常");

  private final int code;
  private final String msg;

  ErrorCode(int code, String msg) {
    this.code = code;
    this.msg = msg;
  }

  public int code() {
    return code;
  }

  public String msg() {
    return msg;
  }
}
