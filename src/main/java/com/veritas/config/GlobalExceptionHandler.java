package com.veritas.config;

import com.veritas.common.ApiResponse;
import com.veritas.common.BizException;
import com.veritas.common.TraceIdFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 全局异常处理（design 错误码定稿）：
 * 业务异常透传错误码；参数类异常 40001（msg 指明字段）；
 * 兜底 50001 且不向调用方泄露内部堆栈（log 留全量，trace_id 关联排障）。
 * 业务错误统一 HTTP 200 + code 语义（对齐平台惯例，与 ApiResponse 包装配合）。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(BizException.class)
  public ResponseEntity<ApiResponse<Void>> handleBiz(BizException e) {
    return ResponseEntity.ok(
        ApiResponse.error(e.getCode(), e.getMessage(), currentTraceId()));
  }

  @ExceptionHandler({
      MissingServletRequestParameterException.class,
      MethodArgumentTypeMismatchException.class,
      IllegalArgumentException.class,
      org.springframework.web.bind.MethodArgumentNotValidException.class})
  public ResponseEntity<ApiResponse<Void>> handleBadParam(Exception e) {
    String field = "";
    if (e instanceof MissingServletRequestParameterException msrpe) {
      field = msrpe.getParameterName();
    } else if (e instanceof MethodArgumentTypeMismatchException matme) {
      field = matme.getName();
    } else if (e instanceof org.springframework.web.bind.MethodArgumentNotValidException manve
        && manve.getBindingResult().getFieldError() != null) {
      field = manve.getBindingResult().getFieldError().getField();
    }
    String msg = field.isEmpty()
        ? "参数非法: " + e.getMessage()
        : "参数非法: 字段 [" + field + "]";
    return ResponseEntity.ok(
        ApiResponse.error(40001, msg, currentTraceId()));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiResponse<Void>> handleUnknown(Exception e) {
    log.error("[global-exception] unhandled, trace_id={}", currentTraceId(), e);
    return ResponseEntity.ok(
        ApiResponse.error(50001, "服务内部异常", currentTraceId()));
  }

  private String currentTraceId() {
    String traceId = MDC.get(TraceIdFilter.MDC_KEY);
    return traceId == null ? "" : traceId;
  }
}
