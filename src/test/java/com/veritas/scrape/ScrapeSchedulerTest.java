package com.veritas.scrape;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.MetricTarget;
import com.veritas.discovery.TargetRegistry;
import com.veritas.mq.MetricProducer;
import com.veritas.scrape.parser.ParseResult;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 调度器单测（tasks.md 任务12）：周期轮语义——分片过滤后的目标经健康过滤→抓取→逐样本投 MQ；
 * 热开关跳整轮、空目标跳抓取、单轮异常不中断、producer 缺席计数降级、生命周期启停。
 */
class ScrapeSchedulerTest {

    private final VeritasProperties properties = new VeritasProperties();
    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final TargetRegistry targetRegistry = mock(TargetRegistry.class);
    private final Scraper scraper = mock(Scraper.class);
    private final TargetHealth targetHealth = mock(TargetHealth.class);
    private final MetricProducer producer = mock(MetricProducer.class);
    private final ObjectProvider<MetricProducer> producerProvider =
            uncheckedProvider(producer);

    private final MetricTarget targetA = new MetricTarget("yibot", "127.0.0.1", 9091,
            MetricTarget.Source.STATIC);
    private final MetricTarget targetB = new MetricTarget("yibot", "127.0.0.2", 9092,
            MetricTarget.Source.STATIC);

    private ScrapeScheduler scheduler;

    @BeforeEach
    void setUp() {
        lenient().when(targetHealth.shouldScrape(any())).thenReturn(true);
        lenient().when(targetRegistry.refresh()).thenReturn(List.of(targetA, targetB));
        properties.getScrape().setInterval(Duration.ofMillis(50));
        scheduler = new ScrapeScheduler(targetRegistry, scraper, targetHealth, producerProvider,
                properties, registry);
    }

    private static ParsedSample sample(String instance) {
        return new ParsedSample("yibot", instance, 1_000L, "yibot_llm_token_total",
                Map.of("tool", "code"), 42.0, SampleKind.COUNTER, "h1");
    }

    private ScrapeOutcome success(MetricTarget target, ParsedSample... samples) {
        return new ScrapeOutcome(target, 1_000L, ScrapeOutcome.Status.SUCCESS,
                new ParseResult(List.of(samples), 0, 0), null, Duration.ofMillis(1));
    }

    @Test
    @DisplayName("完整轮：分片目标全部抓取，成功样本逐条投 MQ，健康上报 true，轮计数 +1")
    void fullRoundScrapesAndDelivers() {
        when(scraper.scrapeAll(anyList())).thenReturn(List.of(
                success(targetA, sample("127.0.0.1:9091"), sample("127.0.0.1:9091")),
                success(targetB, sample("127.0.0.2:9092"))));

        scheduler.runOnceSafely();

        verify(scraper, times(1)).scrapeAll(anyList());
        verify(producer, times(3)).send(any(ParsedSample.class));
        verify(targetHealth).onResult(targetA.instanceKey(), true);
        verify(targetHealth).onResult(targetB.instanceKey(), true);
        assertThat(registry.counter("veritas_scrape_rounds_total").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("veritas.scrape.enabled=false 热开关：整轮跳过，注册表/抓取/投递零交互")
    void disabledSwitchSkipsWholeRound() {
        properties.getScrape().setEnabled(false);

        scheduler.runOnceSafely();

        verifyNoInteractions(targetRegistry, scraper, producer, targetHealth);
    }

    @Test
    @DisplayName("空目标：本轮不发起抓取、不投递（轮计数仍 +1）")
    void emptyTargetsSkipScraping() {
        when(targetRegistry.refresh()).thenReturn(List.of());

        scheduler.runOnceSafely();

        verify(scraper, never()).scrapeAll(anyList());
        verify(producer, never()).send(any(ParsedSample.class));
        assertThat(registry.counter("veritas_scrape_rounds_total").count()).isEqualTo(1.0);
    }


    @Test
    @DisplayName("HTTP 失败：健康上报 false，不投递样本（按目标隔离）")
    void httpFailureMarksUnhealthyAndSkipsDeliver() {
        when(scraper.scrapeAll(anyList())).thenReturn(List.of(new ScrapeOutcome(targetA, 1_000L,
                ScrapeOutcome.Status.HTTP_FAILURE, null, "HTTP 500", Duration.ofMillis(1))));

        scheduler.runOnceSafely();

        verify(targetHealth).onResult(targetA.instanceKey(), false);
        verify(producer, never()).send(any(ParsedSample.class));
    }

    @Test
    @DisplayName("解析失败：目标保持健康标记（上报 true），不投递")
    void parseFailureKeepsTargetHealthy() {
        when(scraper.scrapeAll(anyList())).thenReturn(List.of(new ScrapeOutcome(targetA, 1_000L,
                ScrapeOutcome.Status.PARSE_FAILURE, null, "bad HELP", Duration.ofMillis(1))));

        scheduler.runOnceSafely();

        verify(targetHealth).onResult(targetA.instanceKey(), true);
        verify(producer, never()).send(any(ParsedSample.class));
    }

    @Test
    @DisplayName("不健康目标：抓取前被健康状态机过滤")
    void unhealthyTargetFilteredBeforeScrape() {
        when(targetHealth.shouldScrape(targetA.instanceKey())).thenReturn(false);
        when(targetHealth.shouldScrape(targetB.instanceKey())).thenReturn(true);
        when(scraper.scrapeAll(anyList())).thenReturn(List.of(success(targetB,
                sample("127.0.0.2:9092"))));

        scheduler.runOnceSafely();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricTarget>> captor = ArgumentCaptor.forClass(List.class);
        verify(scraper).scrapeAll(captor.capture());
        assertThat(captor.getValue()).containsExactly(targetB);
    }

    @Test
    @DisplayName("单轮抓取异常：不外抛、计入轮失败，下一轮恢复正常投递")
    void singleRoundExceptionDoesNotBreakLoop() {
        when(scraper.scrapeAll(anyList()))
                .thenThrow(new RuntimeException("boom"))
                .thenReturn(List.of(success(targetA, sample("127.0.0.1:9091"))));

        assertThatCode(() -> scheduler.runOnceSafely()).doesNotThrowAnyException();
        scheduler.runOnceSafely();

        verify(producer, times(1)).send(any(ParsedSample.class));
        assertThat(registry.counter("veritas_scrape_round_failures_total").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("MQ 生产者缺席：样本计数丢弃不外抛（无 MQ 环境降级）")
    void noProducerCountsSamplesDropped() {
        when(scraper.scrapeAll(anyList())).thenReturn(List.of(
                success(targetA, sample("127.0.0.1:9091"), sample("127.0.0.1:9091"))));
        ObjectProvider<MetricProducer> empty = uncheckedProvider(null);

        ScrapeScheduler noProducer = new ScrapeScheduler(targetRegistry, scraper, targetHealth,
                empty, properties, registry);
        assertThatCode(() -> noProducer.runOnceSafely()).doesNotThrowAnyException();

        assertThat(registry.counter("veritas_mq_samples_dropped_total").count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("生命周期：start 后运行且可重复 stop/start；stop 后不再运行")
    void lifecycleStartStopControlsScheduler() {
        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue();

        scheduler.stop();
        assertThat(scheduler.isRunning()).isFalse();

        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue();
        scheduler.stop();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MetricProducer> uncheckedProvider(MetricProducer producer) {
        ObjectProvider<MetricProducer> provider = mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(producer);
        return provider;
    }
}
