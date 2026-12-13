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

import java.io.IOException;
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
 * EventSearchController 契约测试（spec 异常场景 400 段 + 统一包装）：
 * domain 缺失/非法、from/to/dims/page/size 参数非法 40001 且指明字段；
 * 成功 200 + {total,items} + trace_id；page/size 缺省 1/20；trace_id/dims 转发；
 * 业务异常透传。
 */
class EventSearchControllerTest {

    private static final long FROM = 1_740_000_000_000L;
    private static final long TO = FROM + 600_000L;

    private final EventSearchService service = org.mockito.Mockito.mock(EventSearchService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .standaloneSetup(new EventSearchController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter())
                .build();
    }

    private String url(String extra) {
        return "/api/events/search?domain=tool&from=" + FROM + "&to=" + TO + extra;
    }

    private void stubResult(long total, List<Map<String, Object>> items) throws IOException {
        when(service.search(any())).thenReturn(new EventSearchResult(total, items));
    }

    @Test
    @DisplayName("成功：200 + code=0 + data.{total,items} + trace_id 非空")
    void successContract() throws Exception {
        stubResult(1, List.of(Map.of("ts", FROM + 1_000, "trace_id", "t-1",
                "tool", "web_search")));
        mockMvc.perform(get(url("")).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.msg").value("success"))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].tool").value("web_search"))
                .andExpect(jsonPath("$.data.items[0].trace_id").value("t-1"))
                .andExpect(jsonPath("$.trace_id").isNotEmpty());
    }

    @Test
    @DisplayName("缺 domain：40001 且 msg 指明 domain")
    void missingDomain() throws Exception {
        mockMvc.perform(get("/api/events/search?from=" + FROM + "&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("domain")));
    }

    @Test
    @DisplayName("未知 domain：40001 且指明 domain")
    void unknownDomain() throws Exception {
        mockMvc.perform(get("/api/events/search?domain=http&from=" + FROM + "&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("domain")));
    }

    @Test
    @DisplayName("domain 大小写不敏感：Tool 命中 TOOL 域转发")
    void domainCaseInsensitive() throws Exception {
        stubResult(0, List.of());
        mockMvc.perform(get("/api/events/search?domain=Tool&from=" + FROM + "&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        ArgumentCaptor<EventSearchRequest> captor =
                ArgumentCaptor.forClass(EventSearchRequest.class);
        org.mockito.Mockito.verify(service).search(captor.capture());
        assertThat(captor.getValue().domain()).isEqualTo(EventDomain.TOOL);
    }

    @Test
    @DisplayName("from 非数字：40001 且指明字段 from")
    void nonNumericFrom() throws Exception {
        mockMvc.perform(get("/api/events/search?domain=tool&from=abc&to=" + TO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("from")));
    }

    @Test
    @DisplayName("page 非数字：40001 且指明字段 page")
    void nonNumericPage() throws Exception {
        mockMvc.perform(get(url("&page=x")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("page")));
    }

    @Test
    @DisplayName("size 超 100：40001 且指明字段 size")
    void sizeOverLimit() throws Exception {
        mockMvc.perform(get(url("&size=101")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("size")));
    }

    @Test
    @DisplayName("深分页超限：40001 且提示收窄时间窗或过滤条件")
    void deepPagination() throws Exception {
        mockMvc.perform(get(url("&page=10001&size=1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("深分页")));
    }

    @Test
    @DisplayName("时间窗超 30 天：40001")
    void windowOverLimit() throws Exception {
        mockMvc.perform(get("/api/events/search?domain=tool&from=" + FROM
                        + "&to=" + (FROM + 31L * 24 * 60 * 60 * 1000)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001));
    }

    @Test
    @DisplayName("dims 非 k=v 格式：40001 且指明 dims")
    void malformedDims() throws Exception {
        mockMvc.perform(get(url("&dims=tool")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40001))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("dims")));
    }

    @Test
    @DisplayName("trace_id + dims + page/size 解析转发（缺省 page=1/size=20）")
    void parsingAndDefaults() throws Exception {
        stubResult(0, List.of());
        mockMvc.perform(get(url(
                        "&trace_id=t-42&dims=tool=web_search&dims=result=error&page=3&size=50")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        ArgumentCaptor<EventSearchRequest> captor =
                ArgumentCaptor.forClass(EventSearchRequest.class);
        org.mockito.Mockito.verify(service).search(captor.capture());
        EventSearchRequest req = captor.getValue();
        assertThat(req.traceId()).isEqualTo("t-42");
        assertThat(req.dims()).containsOnlyKeys("tool", "result");
        assertThat(req.dims()).containsEntry("tool", "web_search");
        assertThat(req.page()).isEqualTo(3);
        assertThat(req.size()).isEqualTo(50);
    }

    @Test
    @DisplayName("不传 page/size/dims/trace_id：默认 1/20/空集/null")
    void defaultValues() throws Exception {
        stubResult(0, List.of());
        mockMvc.perform(get(url(""))).andExpect(status().isOk());
        ArgumentCaptor<EventSearchRequest> captor =
                ArgumentCaptor.forClass(EventSearchRequest.class);
        org.mockito.Mockito.verify(service).search(captor.capture());
        EventSearchRequest req = captor.getValue();
        assertThat(req.page()).isEqualTo(1);
        assertThat(req.size()).isEqualTo(20);
        assertThat(req.dims()).isEmpty();
        assertThat(req.traceId()).isNull();
    }

    @Test
    @DisplayName("服务层业务异常透传错误码（50001 示例）")
    void bizErrorPropagates() throws Exception {
        when(service.search(any()))
                .thenThrow(new BizException(ErrorCode.STORE_UNAVAILABLE, "存储不可用"));
        mockMvc.perform(get(url("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(50001));
    }

    @Test
    @DisplayName("空返回契约：total=0 + items 空数组（code=0）")
    void emptyResultContract() throws Exception {
        stubResult(0, List.of());
        mockMvc.perform(get(url("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items").isEmpty());
    }
}
