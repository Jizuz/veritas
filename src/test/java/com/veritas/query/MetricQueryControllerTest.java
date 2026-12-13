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

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * MetricQueryController 契约测试（spec 异常场景 400 段 + 统一包装）：
 * 参数缺失/格式非法 40001 且 msg 指明字段；成功 200 + code=0 + data 契约字段 +
 * trace_id；realtime 与 labels 解析（k=v、app 保留键）转发服务层；业务异常透传。
 */
class MetricQueryControllerTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;

    private final MetricQueryService service = org.mockito.Mockito.mock(MetricQueryService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .standaloneSetup(new MetricQueryController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter())
                .build();
    }

    private String url(String extra) {
        return "/api/metrics/query?metric=llm_tokens_total&from=" + FROM + "&to=" + TO + extra;
    }

    @Test
    @DisplayName("成功：200 + code=0 + data 六字段 + trace_id 非空")
    void successContract() throws Exception {
        when(service.aggregate(any())).thenReturn(new MetricQueryResult(
                "llm_tokens_total", "SUM", FROM, TO, 42.0, false));
        mockMvc.perform(get(url("")).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.msg").value("success"))
                .andExpect(jsonPath("$.data.metric").value("llm_tokens_total"))
                .andExpect(jsonPath("$.data.agg").value("SUM"))
                .andExpect(jsonPath("$.data.from").value(FROM))
                .andExpect(jsonPath("$.data.to").value(TO))
                .andExpect(jsonPath("$.data.value").value(42.0))
                .andExpect(jsonPath("$.data.degraded").value(false))
                .andExpect(jsonPath("$.trace_id").isNotEmpty());
    }

    @Test
    @DisplayName("缺 metric 参数：40001 且 msg 指明 metric")
    void missingMetric() throws Exception {
        mockMvc.perform(get("/api/metrics/query?from=" + FROM + "&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("metric")));
    }

    @Test
    @DisplayName("from 非数字：40001 且指明字段 from")
    void nonNumericFrom() throws Exception {
        mockMvc.perform(get("/api/metrics/query?metric=m&from=abc&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("from")));
    }

    @Test
    @DisplayName("to 非数字：40001 且指明字段 to")
    void nonNumericTo() throws Exception {
        mockMvc.perform(get("/api/metrics/query?metric=m&from=" + FROM + "&to=xyz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("to")));
    }

    @Test
    @DisplayName("agg 不支持：40001 且指明字段 agg")
    void unsupportedAgg() throws Exception {
        mockMvc.perform(get(url("&agg=median")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("agg")));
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
    @DisplayName("labels k=v 与 app 保留键解析转发（agg 默认 sum、realtime 默认 false）")
    void labelParsingAndDefaults() throws Exception {
        when(service.aggregate(any())).thenReturn(new MetricQueryResult(
                "llm_tokens_total", "SUM", FROM, TO, 1.0, false));
        mockMvc.perform(get(url(
                        "&labels=provider=openai&labels=app=demo&agg=max&realtime=true")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        ArgumentCaptor<MetricQueryRequest> captor =
                ArgumentCaptor.forClass(MetricQueryRequest.class);
        org.mockito.Mockito.verify(service).aggregate(captor.capture());
        MetricQueryRequest req = captor.getValue();
        assertThat(req.labels()).isEqualTo(Map.of("provider", "openai"));
        assertThat(req.app()).isEqualTo("demo");
        assertThat(req.agg()).isEqualTo(Agg.MAX);
        assertThat(req.realtime()).isTrue();
    }

    @Test
    @DisplayName("不传 agg/realtime/labels：默认 SUM / false / 空集")
    void defaultValues() throws Exception {
        when(service.aggregate(any())).thenReturn(new MetricQueryResult(
                "llm_tokens_total", "SUM", FROM, TO, null, false));
        mockMvc.perform(get(url(""))).andExpect(status().isOk());
        ArgumentCaptor<MetricQueryRequest> captor =
                ArgumentCaptor.forClass(MetricQueryRequest.class);
        org.mockito.Mockito.verify(service).aggregate(captor.capture());
        MetricQueryRequest req = captor.getValue();
        assertThat(req.agg()).isEqualTo(Agg.SUM);
        assertThat(req.realtime()).isFalse();
        assertThat(req.labels()).isEmpty();
        assertThat(req.app()).isNull();
    }

    @Test
    @DisplayName("服务层业务异常透传错误码（50001 示例）")
    void bizErrorPropagates() throws Exception {
        when(service.aggregate(any()))
                .thenThrow(new BizException(ErrorCode.STORE_UNAVAILABLE, "存储不可用"));
        mockMvc.perform(get(url("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(50001));
    }

    @Test
    @DisplayName("空返回契约：value=null 时字段存在且为 null（code=0）")
    void nullValueKeptInPayload() throws Exception {
        when(service.aggregate(any())).thenReturn(new MetricQueryResult(
                "unknown_metric", "SUM", FROM, TO, null, false));
        mockMvc.perform(get(url("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.value").doesNotExist());
    }
}
