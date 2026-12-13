package com.veritas.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * trace_id 过滤器（spec：trace 上下文请求头自动透传，响应包装携带 trace_id）：
 * 入站读 X-Request-Id（无则生成），写 MDC 供日志与响应包装取用，响应头回写，
 * 请求结束清理 MDC（防止线程复用串染）。
 */
@Component
public class TraceIdFilter extends OncePerRequestFilter {

  public static final String TRACE_HEADER = "X-Request-Id";
  public static final String MDC_KEY = "trace_id";

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    String traceId = request.getHeader(TRACE_HEADER);
    if (traceId == null || traceId.isBlank()) {
      traceId = UUID.randomUUID().toString().replace("-", "");
    }
    MDC.put(MDC_KEY, traceId);
    response.setHeader(TRACE_HEADER, traceId);
    try {
      filterChain.doFilter(request, response);
    } finally {
      MDC.remove(MDC_KEY);
    }
  }
}
