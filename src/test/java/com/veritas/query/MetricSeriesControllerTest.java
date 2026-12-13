package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.common.TraceIdFilter;
import com.veritas.config.GlobalExceptionHandler;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * MetricSeriesController 契约测试（spec metric-query 异常场景 + 统一包装）：
 * 参数格式非法 40001 指明字段；成功 200 + code=0 + data 四字段 + trace_id；
 * interval/percentile/labels 解析与缺省转发服务层；业务异常透传。
 */
class MetricSeriesControllerTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;

    private final MetricSeriesService service = org.mockito.Mockito.mock(MetricSeriesService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .standaloneSetup(new MetricSeriesController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter())
                .build();
    }

    private String url(String extra) {
        return "/api/metrics/series?metric=llm_tokens_total&from=" + FROM + "&to=" + TO + extra;
    }

    @Test
    @DisplayName("成功：200 + code=0 + data {metric,interval,points,degraded} + trace_id 非空")
    void successContract() throws Exception {
        when(service.series(any())).thenReturn(new MetricSeriesResult("llm_tokens_total", "1m",
                List.of(new SeriesPoint(FROM, 10.0), new SeriesPoint(FROM + 60_000, 20.0)), false));
        mockMvc.perform(get(url("")).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.msg").value("success"))
                .andExpect(jsonPath("$.data.metric").value("llm_tokens_total"))
                .andExpect(jsonPath("$.data.interval").value("1m"))
                .andExpect(jsonPath("$.data.points.length()").value(2))
                .andExpect(jsonPath("$.data.points[0].ts").value(FROM))
                .andExpect(jsonPath("$.data.points[0].value").value(10.0))
                .andExpect(jsonPath("$.data.points[1].value").value(20.0))
                .andExpect(jsonPath("$.data.degraded").value(false))
                .andExpect(jsonPath("$.trace_id").isNotEmpty());
    }

    @Test
    @DisplayName("缺 metric 参数：40001 且 msg 指明 metric")
    void missingMetric() throws Exception {
        mockMvc.perform(get("/api/metrics/series?from=" + FROM + "&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("metric")));
    }

    @Test
    @DisplayName("from 非数字：40001 且指明字段 from")
    void nonNumericFrom() throws Exception {
        mockMvc.perform(get("/api/metrics/series?metric=m&from=abc&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("from")));
    }

    @Test
    @DisplayName("from >= to：40001 且指明时间窗")
    void reversedWindow() throws Exception {
        mockMvc.perform(get("/api/metrics/series?metric=m&from=" + TO + "&to=" + FROM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("from")));
    }

    @Test
    @DisplayName("interval 不支持：40001 且指明字段 interval")
    void unsupportedInterval() throws Exception {
        mockMvc.perform(get(url("&interval=30s")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("interval")));
    }

    @Test
    @DisplayName("percentile 不支持：40001 且指明字段 percentile")
    void unsupportedPercentile() throws Exception {
        mockMvc.perform(get(url("&percentile=p95")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("percentile")));
    }

    @Test
    @DisplayName("labels 非 k=v 格式：40001 且指明 labels")
    void malformedLabel() throws Exception {
        mockMvc.perform(get(url("&labels=provider")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("labels")));
    }

    @Test
    @DisplayName("labels k=v 与 app 保留键解析转发 + interval/percentile 透传")
    void labelParsingAndPassthrough() throws Exception {
        when(service.series(any())).thenReturn(
                new MetricSeriesResult("llm_tokens_total", "5m", List.of(), false));
        mockMvc.perform(get(url("&labels=provider=openai&labels=app=demo"
                        + "&interval=5m&percentile=p99")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        ArgumentCaptor<MetricSeriesRequest> captor =
                ArgumentCaptor.forClass(MetricSeriesRequest.class);
        org.mockito.Mockito.verify(service).series(captor.capture());
        MetricSeriesRequest req = captor.getValue();
        assertThat(req.labels()).isEqualTo(Map.of("provider", "openai"));
        assertThat(req.app()).isEqualTo("demo");
        assertThat(req.interval()).isEqualTo(Interval.MIN_5);
        assertThat(req.percentile()).isEqualTo(Percentile.P99);
    }

    @Test
    @DisplayName("不传 interval/percentile/labels：默认 1m / null / 空集")
    void defaultValues() throws Exception {
        when(service.series(any())).thenReturn(
                new MetricSeriesResult("llm_tokens_total", "1m", List.of(), false));
        mockMvc.perform(get(url(""))).andExpect(status().isOk());
        ArgumentCaptor<MetricSeriesRequest> captor =
                ArgumentCaptor.forClass(MetricSeriesRequest.class);
        org.mockito.Mockito.verify(service).series(captor.capture());
        MetricSeriesRequest req = captor.getValue();
        assertThat(req.interval()).isEqualTo(Interval.MIN_1);
        assertThat(req.percentile()).isNull();
        assertThat(req.labels()).isEmpty();
        assertThat(req.app()).isNull();
    }

    @Test
    @DisplayName("服务层业务异常透传错误码（40001 mapping 未找示例）")
    void bizErrorPropagates() throws Exception {
        when(service.series(any()))
                .thenThrow(new BizException(ErrorCode.BAD_PARAM, "参数非法: percentile 口径未配置"));
        mockMvc.perform(get(url("&percentile=p99")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("percentile")));
    }

    @Test
    @DisplayName("空序列契约：points 空数组（code=0 正常空返回）")
    void emptyPointsContract() throws Exception {
        when(service.series(any())).thenReturn(
                new MetricSeriesResult("unknown", "1m", List.of(), false));
        mockMvc.perform(get(url("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.points").isEmpty());
    }
}
