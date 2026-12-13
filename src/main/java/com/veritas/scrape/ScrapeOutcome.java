package com.veritas.scrape;

import com.veritas.discovery.MetricTarget;
import com.veritas.scrape.parser.ParseResult;
import java.time.Duration;

/**
 * 单目标抓取结果（design「抓取侧降级」：网络失败按目标隔离，解析失败目标保持健康标记）。
 *
 * @param target 抓取目标
 * @param ts 采集时间戳（毫秒）
 * @param status 结果状态
 * @param result 成功时的解析产物（失败为 null）
 * @param error 失败原因摘要（成功为 null）
 * @param duration 本次抓取耗时（超时隔离观测）
 */
public record ScrapeOutcome(
    MetricTarget target, long ts, Status status, ParseResult result, String error,
    Duration duration) {

  /** spec「异常场景」：HTTP 失败计入健康状态机；解析失败只计数、目标保持健康标记。 */
  public enum Status {
    SUCCESS,
    HTTP_FAILURE,
    PARSE_FAILURE
  }

  public boolean successful() {
    return status == Status.SUCCESS;
  }
}
