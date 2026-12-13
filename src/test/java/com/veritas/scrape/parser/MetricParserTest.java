package com.veritas.scrape.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.veritas.config.VeritasProperties;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 文本协议解析器单测（design「单元测试覆盖」：标准/畸形/HELP-缺失样本 + label 白名单过滤
 * + histogram _count/_sum 拆分 + labels_hash 确定性）。
 */
class MetricParserTest {

  private final MetricParser parser = new MetricParser(new VeritasProperties());

  private static final String APP = "yibot";
  private static final String INSTANCE = "10.0.0.1:8080";
  private static final long TS = 1733500000000L;

  @Test
  @DisplayName("标准 counter/gauge 解析：kind 正确 + label 白名单过滤 + 黑名单计数")
  void counterAndGaugeParsedWithLabelFiltering() throws ParseException {
    String text = """
        # HELP yibot_llm_token_total Token usage total.
        # TYPE yibot_llm_token_total counter
        yibot_llm_token_total{tool="code",provider="openai",uid="u123",region="cn"} 42.5
        # HELP yibot_cpu_percent CPU usage.
        # TYPE yibot_cpu_percent gauge
        yibot_cpu_percent{instance="i1"} 13.5
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).hasSize(2);
    assertThat(result.droppedLabels()).isEqualTo(1); // uid 黑名单命中
    assertThat(result.droppedFamilies()).isZero();

    ParsedSample counter = result.samples().stream()
        .filter(s -> s.metric().equals("yibot_llm_token_total")).findFirst().orElseThrow();
    assertThat(counter.kind()).isEqualTo(SampleKind.COUNTER);
    assertThat(counter.value()).isEqualTo(42.5);
    assertThat(counter.app()).isEqualTo(APP);
    assertThat(counter.instance()).isEqualTo(INSTANCE);
    assertThat(counter.ts()).isEqualTo(TS);
    // tool/provider 白名单保留；uid（黑名单）与 region（白名单外）均丢弃
    assertThat(counter.labels()).containsOnlyKeys("tool", "provider");

    ParsedSample gauge = result.samples().stream()
        .filter(s -> s.metric().equals("yibot_cpu_percent")).findFirst().orElseThrow();
    assertThat(gauge.kind()).isEqualTo(SampleKind.GAUGE);
    assertThat(gauge.value()).isEqualTo(13.5);
  }

  @Test
  @DisplayName("histogram 拆分：_count/_sum 入样本，_bucket 丢弃")
  void histogramCountSumSplit() throws ParseException {
    String text = """
        # HELP yibot_latency_seconds Latency.
        # TYPE yibot_latency_seconds histogram
        yibot_latency_seconds_bucket{le="1.0"} 3
        yibot_latency_seconds_bucket{le="+Inf"} 5
        yibot_latency_seconds_sum 7.5
        yibot_latency_seconds_count 5
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).hasSize(2);
    assertThat(result.samples()).anySatisfy(s -> {
      assertThat(s.metric()).isEqualTo("yibot_latency_seconds_count");
      assertThat(s.kind()).isEqualTo(SampleKind.HISTOGRAM_COUNT);
      assertThat(s.value()).isEqualTo(5.0);
      assertThat(s.labels()).isEmpty();
    });
    assertThat(result.samples()).anySatisfy(s -> {
      assertThat(s.metric()).isEqualTo("yibot_latency_seconds_sum");
      assertThat(s.kind()).isEqualTo(SampleKind.HISTOGRAM_SUM);
      assertThat(s.value()).isEqualTo(7.5);
    });
  }

  @Test
  @DisplayName("summary 同 histogram 口径：quantile 样本丢弃，_count/_sum 保留")
  void summarySameTreatmentAsHistogram() throws ParseException {
    String text = """
        # HELP yibot_tool_latency Latency summary.
        # TYPE yibot_tool_latency summary
        yibot_tool_latency{quantile="0.99",tool="code"} 0.25
        yibot_tool_latency_sum{tool="code"} 0.7
        yibot_tool_latency_count{tool="code"} 10
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).hasSize(2);
    assertThat(result.samples()).noneMatch(s -> s.labels().containsKey("quantile"));
    assertThat(result.samples()).anyMatch(
        s -> s.kind() == SampleKind.HISTOGRAM_COUNT && s.value() == 10.0);
    assertThat(result.samples()).anyMatch(
        s -> s.kind() == SampleKind.HISTOGRAM_SUM && s.value() == 0.7);
  }

  @Test
  @DisplayName("label 值转义解码：反斜杠转义序列还原")
  void labelValueEscapingDecoded() throws ParseException {
    String text = """
        # HELP m Help.
        # TYPE m gauge
        m{tool="a\\"b\\nc\\\\d"} 1
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples().get(0).labels().get("tool")).isEqualTo("a\"b\nc\\d");
  }

  @Test
  @DisplayName("labels_hash 确定性：同 series 不同行序同 hash，不同 series 异 hash")
  void labelsHashDeterministic() {
    String hashOne = MetricParser.labelsHashOf(Map.of("tool", "code", "provider", "openai"));
    String hashTwo = MetricParser.labelsHashOf(Map.of("provider", "openai", "tool", "code"));
    String hashOther = MetricParser.labelsHashOf(Map.of("tool", "chat", "provider", "openai"));
    assertThat(hashOne).isEqualTo(hashTwo);
    assertThat(hashOne).isNotEqualTo(hashOther);
    assertThat(hashOne).hasSize(16);
  }

  @Test
  @DisplayName("缺 TYPE/HELP 的 family 丢弃并计数，不影响其他 family")
  void missingTypeOrHelpFamilyDropped() throws ParseException {
    String text = """
        # HELP good_metric Good.
        # TYPE good_metric gauge
        good_metric 1
        untyped_metric{tool="code"} 2
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).hasSize(1);
    assertThat(result.droppedFamilies()).isEqualTo(1);
    assertThat(result.samples().get(0).metric()).isEqualTo("good_metric");
  }

  @Test
  @DisplayName("畸形文本抛 ParseException（调用方丢整轮）")
  void malformedTextThrows() {
    String text = """
        # HELP m Help.
        # TYPE m gauge
        m{tool="unclosed 1
        """;
    assertThatThrownBy(() -> parser.parse(APP, INSTANCE, TS, text))
        .isInstanceOf(ParseException.class);
  }

  @Test
  @DisplayName("特殊数值：NaN/+Inf/-Inf 支持")
  void nanAndInfinityValues() throws ParseException {
    String text = """
        # HELP m Help.
        # TYPE m gauge
        m NaN
        # HELP m2 Help.
        # TYPE m2 gauge
        m2{tool="code"} +Inf
        # HELP m3 Help.
        # TYPE m3 gauge
        m3{tool="code"} -Inf
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).extracting(ParsedSample::value)
        .containsExactlyInAnyOrder(Double.NaN, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY);
  }

  @Test
  @DisplayName("counter OpenMetrics _total 后缀形态接受（metric 名原样保留）")
  void counterTotalSuffixAccepted() throws ParseException {
    String text = """
        # HELP foo Foo.
        # TYPE foo counter
        foo_total 1
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples()).hasSize(1);
    assertThat(result.samples().get(0).metric()).isEqualTo("foo_total");
    assertThat(result.samples().get(0).kind()).isEqualTo(SampleKind.COUNTER);
  }

  @Test
  @DisplayName("样本带可选 timestamp 段：忽略以采集 ts 为准")
  void optionalTimestampIgnored() throws ParseException {
    String text = """
        # HELP m Help.
        # TYPE m gauge
        m 1.5 1733490000000
        """;
    ParseResult result = parser.parse(APP, INSTANCE, TS, text);
    assertThat(result.samples().get(0).ts()).isEqualTo(TS);
    assertThat(result.samples().get(0).value()).isEqualTo(1.5);
  }
}

