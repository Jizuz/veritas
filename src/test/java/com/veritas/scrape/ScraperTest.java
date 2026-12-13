package com.veritas.scrape;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.MetricTarget;
import com.veritas.scrape.parser.MetricParser;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 抓取器单测（tasks.md 任务6：MockWebServer 慢响应 → 单目标独立超时 + 整轮耗时不受拖累；
 * spec「异常场景」解析失败目标保持健康语义）。
 */
class ScraperTest {

  private static final String METRICS_TEXT = """
      # HELP yibot_llm_token_total Token usage total.
      # TYPE yibot_llm_token_total counter
      yibot_llm_token_total{tool="code",uid="u1"} 42
      """;

  private final VeritasProperties properties = new VeritasProperties();
  private final MeterRegistry registry = new SimpleMeterRegistry();
  private final MockWebServer server = new MockWebServer();

  private Scraper newScraper(Duration timeout) {
    properties.getScrape().setTimeout(timeout);
    return new Scraper(properties, new MetricParser(properties), registry);
  }

  private MetricTarget target(MockWebServer s, String app) {
    return new MetricTarget(app, "localhost", s.getPort(), MetricTarget.Source.STATIC);
  }

  @AfterEach
  void tearDown() throws Exception {
    server.shutdown();
  }

  @Test
  @DisplayName("抓取成功：样本解析 + veritas_scrape_success_total/duration/labels_dropped 指标")
  void scrapeSuccessUpdatesMetrics() throws Exception {
    server.start();
    server.enqueue(new MockResponse().setBody(METRICS_TEXT).setResponseCode(200));
    try (Scraper scraper = newScraper(Duration.ofSeconds(2))) {
      MetricTarget target = target(server, "yibot");
      ScrapeOutcome outcome = scraper.scrape(target);
      assertThat(outcome.status()).isEqualTo(ScrapeOutcome.Status.SUCCESS);
      assertThat(outcome.result().samples()).hasSize(1);
      assertThat(outcome.result().samples().get(0).metric()).isEqualTo("yibot_llm_token_total");
      assertThat(outcome.result().samples().get(0).labels()).containsOnlyKeys("tool");
      assertThat(outcome.duration()).isNotNull();
      assertThat(registry.counter("veritas_scrape_success_total", "target",
          target.instanceKey()).count()).isEqualTo(1.0);
      assertThat(registry.counter("veritas_labels_dropped_total").count()).isEqualTo(1.0);
      assertThat(registry.get("veritas_scrape_duration_seconds").timer().count()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("HTTP 500 → HTTP_FAILURE + veritas_scrape_failures_total 计数")
  void httpErrorCountsFailure() throws Exception {
    server.start();
    server.enqueue(new MockResponse().setResponseCode(500).setBody("boom"));
    try (Scraper scraper = newScraper(Duration.ofSeconds(2))) {
      MetricTarget target = target(server, "yibot");
      ScrapeOutcome outcome = scraper.scrape(target);
      assertThat(outcome.status()).isEqualTo(ScrapeOutcome.Status.HTTP_FAILURE);
      assertThat(registry.counter("veritas_scrape_failures_total", "target",
          target.instanceKey()).count()).isEqualTo(1.0);
    }
  }

  @Test
  @DisplayName("单目标独立超时：慢响应在 timeout 内被切断（不无限等待）")
  void slowTargetTimesOutIndependently() throws Exception {
    server.start();
    server.enqueue(new MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("{}"));
    try (Scraper scraper = newScraper(Duration.ofMillis(300))) {
      long start = System.nanoTime();
      ScrapeOutcome outcome = scraper.scrape(target(server, "yibot"));
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
      assertThat(outcome.status()).isEqualTo(ScrapeOutcome.Status.HTTP_FAILURE);
      assertThat(elapsed).isLessThan(Duration.ofSeconds(2)); // 独立超时硬上限生效
    }
  }

  @Test
  @DisplayName("超时隔离：scrapeAll 慢目标不拖累快目标（并行 + 各自独立超时）")
  void scrapeAllSlowTargetDoesNotBlockFastOnes() throws Exception {
    MockWebServer slow = new MockWebServer();
    slow.start();
    slow.enqueue(new MockResponse().setHeadersDelay(2, TimeUnit.SECONDS));
    server.start();
    server.enqueue(new MockResponse().setBody(METRICS_TEXT).setResponseCode(200));
    try (Scraper scraper = newScraper(Duration.ofMillis(300))) {
      MetricTarget slowTarget = new MetricTarget("slow", "localhost", slow.getPort(),
          MetricTarget.Source.STATIC);
      MetricTarget fastTarget = new MetricTarget("fast", "localhost", server.getPort(),
          MetricTarget.Source.STATIC);
      long start = System.nanoTime();
      List<ScrapeOutcome> outcomes = scraper.scrapeAll(List.of(slowTarget, fastTarget));
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
      assertThat(elapsed).isLessThan(Duration.ofSeconds(2)); // 整轮不被单目标拖累
      assertThat(outcomes).hasSize(2);
      assertThat(outcomes.stream().filter(ScrapeOutcome::successful)).hasSize(1);
      slow.shutdown();
    }
  }

  @Test
  @DisplayName("解析失败：PARSE_FAILURE + parse_failures 计数，不计入网络失败指标")
  void parseFailureDoesNotCountAsHttpFailure() throws Exception {
    server.start();
    server.enqueue(new MockResponse().setBody("metric{label=\"unclosed 1\n").setResponseCode(200));
    try (Scraper scraper = newScraper(Duration.ofSeconds(2))) {
      MetricTarget target = target(server, "yibot");
      ScrapeOutcome outcome = scraper.scrape(target);
      assertThat(outcome.status()).isEqualTo(ScrapeOutcome.Status.PARSE_FAILURE);
      assertThat(registry.counter("veritas_parse_failures_total", "target",
          target.instanceKey()).count()).isEqualTo(1.0);
      assertThat(registry.counter("veritas_scrape_failures_total", "target",
          target.instanceKey()).count()).isZero(); // spec：解析失败目标保持健康标记
    }
  }

  @Test
  @DisplayName("目标隔离：不可达目标不影响其他目标抓取")
  void unreachableTargetIsolated() throws Exception {
    server.start();
    server.enqueue(new MockResponse().setBody(METRICS_TEXT).setResponseCode(200));
    try (Scraper scraper = newScraper(Duration.ofMillis(500))) {
      MetricTarget dead = new MetricTarget("dead", "127.0.0.1", 1, MetricTarget.Source.STATIC);
      MetricTarget alive = new MetricTarget("alive", "localhost", server.getPort(),
          MetricTarget.Source.STATIC);
      List<ScrapeOutcome> outcomes = scraper.scrapeAll(List.of(dead, alive));
      assertThat(outcomes.stream().filter(o -> o.target().app().equals("alive"))
          .allMatch(ScrapeOutcome::successful)).isTrue();
      assertThat(outcomes.stream().filter(o -> o.target().app().equals("dead"))
          .allMatch(o -> o.status() == ScrapeOutcome.Status.HTTP_FAILURE)).isTrue();
    }
  }
}
