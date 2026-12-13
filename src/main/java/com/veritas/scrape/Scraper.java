package com.veritas.scrape;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.MetricTarget;
import com.veritas.scrape.parser.MetricParser;
import com.veritas.scrape.parser.ParseException;
import com.veritas.scrape.parser.ParseResult;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 抓取器（design「抓取管道」）：HTTP 拉取 /metrics + 解析；每目标独立超时（JDK HttpClient
 * request timeout）+ 线程池并行隔离（单目标慢不拖整轮）+ future 硬上限兜底 body 慢读；
 * 自举指标 veritas_scrape_* / parse_failures / labels_dropped 本类接齐。
 *
 * <p>观测失败不阻断：所有 IO/解析异常转为失败 outcome，绝不外抛（spec「异常场景」）。
 * 线程池固定 8（P5 压测后回归调优）。
 */
public class Scraper implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(Scraper.class);

  private static final int POOL_SIZE = 8;
  private static final AtomicInteger POOL_SEQ = new AtomicInteger();

  private final MetricParser parser;
  private final MeterRegistry registry;
  private final Duration timeout;
  private final HttpClient httpClient;
  private final ExecutorService executor;

  public Scraper(VeritasProperties properties, MetricParser parser, MeterRegistry registry) {
    this.parser = parser;
    this.registry = registry;
    this.timeout = properties.getScrape().getTimeout();
    this.httpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    this.executor = Executors.newFixedThreadPool(POOL_SIZE, task -> {
      Thread thread = new Thread(task, "veritas-scrape-" + POOL_SEQ.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    });
  }

  /** 抓取单目标（独立超时：request timeout + 2×timeout future 硬上限兜底）。 */
  public ScrapeOutcome scrape(MetricTarget target) {
    return await(target, executor.submit(() -> scrapeOne(target)));
  }

  /** 并行抓取目标集合：单目标超时/异常不影响其他目标（spec「异常场景」按目标隔离）。 */
  public List<ScrapeOutcome> scrapeAll(Collection<MetricTarget> targets) {
    List<Future<ScrapeOutcome>> futures = new ArrayList<>(targets.size());
    for (MetricTarget target : targets) {
      futures.add(executor.submit(() -> scrapeOne(target)));
    }
    List<ScrapeOutcome> outcomes = new ArrayList<>(targets.size());
    for (MetricTarget target : targets) {
      outcomes.add(await(target, futures.remove(0)));
    }
    return outcomes;
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }

  private ScrapeOutcome await(MetricTarget target, Future<ScrapeOutcome> future) {
    try {
      return future.get(hardLimit().toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      return failure(target, "hard timeout", null);
    } catch (ExecutionException e) {
      return failure(target, String.valueOf(e.getCause()), null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failure(target, "interrupted", null);
    }
  }

  // ---- 后续块追加 ----
  private ScrapeOutcome scrapeOne(MetricTarget target) {
    long start = System.nanoTime();
    long ts = System.currentTimeMillis();
    try {
      HttpRequest request = HttpRequest.newBuilder(target.scrapeUri())
          .timeout(timeout)
          .header("Accept", "text/plain; version=0.0.4")
          .GET()
          .build();
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString());
      Duration duration = Duration.ofNanos(System.nanoTime() - start);
      if (response.statusCode() < 200 || response.statusCode() >= 300) {
        return failure(target, "HTTP " + response.statusCode(), duration);
      }
      return parse(target, ts, response.body(), duration, start);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return failure(target, e.getClass().getSimpleName() + ": " + e.getMessage(),
          Duration.ofNanos(System.nanoTime() - start));
    }
  }

  private ScrapeOutcome parse(MetricTarget target, long ts, String body, Duration duration,
      long start) {
    try {
      ParseResult result = parser.parse(target.app(), instance(target), ts, body);
      if (result.droppedLabels() > 0 && registry != null) {
        registry.counter("veritas_labels_dropped_total").increment(result.droppedLabels());
      }
      if (registry != null) {
        registry.counter("veritas_scrape_success_total", "target", target.instanceKey())
            .increment();
        Timer.builder("veritas_scrape_duration_seconds")
            .description("抓取耗时")
            .register(registry)
            .record(duration);
      }
      return new ScrapeOutcome(target, ts, ScrapeOutcome.Status.SUCCESS, result, null, duration);
    } catch (ParseException e) {
      // spec「异常场景」：解析失败该轮丢弃并计数，目标保持健康标记（不进网络失败口径）
      if (registry != null) {
        registry.counter("veritas_parse_failures_total", "target", target.instanceKey())
            .increment();
      }
      log.warn("parse failed target={} reason={}", target.instanceKey(), e.getMessage());
      return new ScrapeOutcome(target, ts, ScrapeOutcome.Status.PARSE_FAILURE, null,
          e.getMessage(), Duration.ofNanos(System.nanoTime() - start));
    }
  }

  private ScrapeOutcome failure(MetricTarget target, String reason, Duration duration) {
    if (registry != null) {
      registry.counter("veritas_scrape_failures_total", "target", target.instanceKey())
          .increment();
    }
    Duration d = duration != null ? duration : Duration.ZERO;
    log.debug("scrape failed target={} reason={}", target.instanceKey(), reason);
    return new ScrapeOutcome(target, System.currentTimeMillis(),
        ScrapeOutcome.Status.HTTP_FAILURE, null, reason, d);
  }

  private Duration hardLimit() {
    return timeout.multipliedBy(2).plusMillis(500);
  }

  private String instance(MetricTarget target) {
    return target.host() + ":" + target.port();
  }
}

