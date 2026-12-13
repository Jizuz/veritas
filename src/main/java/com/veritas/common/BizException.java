package com.veritas.common;

/**
 * 业务异常：携带错误码（见 ErrorCode），由 GlobalExceptionHandler 统一包装。
 */
public class BizException extends RuntimeException {

  private final int code;

  public BizException(ErrorCode errorCode, String message) {
    super(message);
    this.code = errorCode.code();
  }

  public BizException(ErrorCode errorCode, String message, Throwable cause) {
    super(message, cause);
    this.code = errorCode.code();
  }

  public int getCode() {
    return code;
  }
}
