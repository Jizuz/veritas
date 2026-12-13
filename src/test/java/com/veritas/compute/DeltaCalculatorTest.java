package com.veritas.compute;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 差值计算器全场景：design「快照推进保护」矩阵穷尽 + tasks 六分支（首采/正常/乱序/归零/
 * 重复/相等）+ 边界（ts 相等 / v 相等 / 首采）+ histogram _count/_sum counter 语义 + gauge 三态。
 */
class DeltaCalculatorTest {

  private static final String APP = "demo";
  private static final String INSTANCE = "10.0.0.1:8080";

  private ParsedSample sample(SampleKind kind, long ts, double value) {
    return new ParsedSample(APP, INSTANCE, ts, "http_requests_total",
        Map.of("path", "/api"), value, kind, "h1");
  }

  @Test
  @DisplayName("首采 counter：无快照不产增量（防全量误报），推进建立基线")
  void firstScrapeCounterNoDeltaButAdvances() {
    DeltaResult result = DeltaCalculator.delta(null, sample(SampleKind.COUNTER, 100L, 10.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("正常差值：v>last 且 ts 新 → v-last 并推进")
  void counterNormalDelta() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(100L, 10.0), sample(SampleKind.COUNTER, 200L, 25.0));
    assertThat(result.delta()).hasValue(15.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("乱序丢弃：ts 旧且 v 更大 → 丢弃不写、快照不回退")
  void outOfOrderLargerValueDropped() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 100L, 30.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isFalse();
  }

  @Test
  @DisplayName("乱序丢弃：ts 旧且 v 更小（design ≤ 且 ts 不新）→ 丢弃不写、不推进")
  void outOfOrderSmallerValueDropped() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 100L, 20.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isFalse();
  }

  @Test
  @DisplayName("counter 归零：v<last 且 ts 新 → 差值记 0，以当前值重建基线（spec 重启口径）")
  void counterResetRecordsZeroDelta() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 300L, 5.0));
    assertThat(result.delta()).hasValue(0.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("重复消费：同 ts 同 v → 不产增量（差值 0 效果）、不推进")
  void duplicateSampleDropped() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 200L, 25.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isFalse();
  }

  @Test
  @DisplayName("相等边界：v 相等且 ts 新 → 差值 0 并推进（序列连续，快照 ts 单调）")
  void equalValueNewTsZeroDelta() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 300L, 25.0));
    assertThat(result.delta()).hasValue(0.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("相等边界：ts 相等且 v 更大（同轮乱序）→ 丢弃不推进")
  void sameTsLargerValueDropped() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 25.0), sample(SampleKind.COUNTER, 200L, 30.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isFalse();
  }

  @Test
  @DisplayName("gauge 首采：直采出值（即时语义）并建立快照")
  void gaugeFirstScrapeDirectValue() {
    DeltaResult result = DeltaCalculator.delta(null, sample(SampleKind.GAUGE, 100L, 80.0));
    assertThat(result.delta()).hasValue(80.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("gauge 直通：ts 新值下降仍直采最新值并推进")
  void gaugePassThroughEvenWhenLower() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 80.0), sample(SampleKind.GAUGE, 300L, 60.0));
    assertThat(result.delta()).hasValue(60.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("gauge 乱序：ts 旧 → 丢弃不推进（旧值不覆盖新值）")
  void gaugeOutOfOrderDropped() {
    DeltaResult result =
        DeltaCalculator.delta(new MetricSnapshot(200L, 80.0), sample(SampleKind.GAUGE, 100L, 99.0));
    assertThat(result.delta()).isEmpty();
    assertThat(result.advance()).isFalse();
  }

  @Test
  @DisplayName("histogram _count 按 counter 语义：正常差值")
  void histogramCountUsesCounterDelta() {
    DeltaResult result = DeltaCalculator.delta(new MetricSnapshot(100L, 10.0),
        sample(SampleKind.HISTOGRAM_COUNT, 200L, 18.0));
    assertThat(result.delta()).hasValue(8.0);
    assertThat(result.advance()).isTrue();
  }

  @Test
  @DisplayName("histogram _sum 按 counter 语义：归零记 0 并重建基线")
  void histogramSumResetZeroDelta() {
    DeltaResult result = DeltaCalculator.delta(new MetricSnapshot(200L, 50.0),
        sample(SampleKind.HISTOGRAM_SUM, 300L, 2.0));
    assertThat(result.delta()).hasValue(0.0);
    assertThat(result.advance()).isTrue();
  }
}
