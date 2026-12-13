package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.veritas.query.MetricQueryController;
import com.veritas.query.MetricQueryRequest;
import com.veritas.query.MetricQueryResult;
import com.veritas.query.MetricQueryService;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 任务 17 拦截器链红→绿（standalone MockMvc：鉴权 → 限流 → controller，
 * 异常经全局包装统一错误码）。
 */
class ApiGuardIntegrationTest {

    private final MetricQueryService queryService = mock(MetricQueryService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        VeritasProperties properties = new VeritasProperties();
        properties.getSecurity().getToken().setEnabled(false);
        AuthInterceptor auth = new AuthInterceptor(new StaticTokenVerifier(properties));
        RateLimitInterceptor rateLimit = new RateLimitInterceptor(new SentinelGuard());
        mockMvc = MockMvcBuilders
                .standaloneSetup(new MetricQueryController(queryService))
                .addInterceptors(auth, rateLimit)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @BeforeEach
    @AfterEach
    void cleanRules() {
        FlowRuleManager.loadRules(List.of());
    }

    private void stubOk() {
        when(queryService.aggregate(any())).thenReturn(
                new MetricQueryResult("m", "SUM", 1L, 2L, 5.0, false));
    }

    private static String url() {
        return "/api/metrics/query?metric=m&from=1000&to=2000";
    }

    @Test
    @DisplayName("token 关闭（默认）：请求放行 code=0，service 真实调用")
    void tokenDisabledPasses() throws Exception {
        stubOk();
        mockMvc.perform(get(url()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.value").value(5.0));
        verify(queryService, times(1)).aggregate(any(MetricQueryRequest.class));
    }

    @Test
    @DisplayName("token 开启 + 缺 Authorization：40101 且不触达 service")
    void tokenEnabledRejectsMissingHeader() throws Exception {
        VeritasProperties properties = new VeritasProperties();
        properties.getSecurity().getToken().setEnabled(true);
        properties.getSecurity().getToken().setValue("secret");
        mockMvc = MockMvcBuilders
                .standaloneSetup(new MetricQueryController(queryService))
                .addInterceptors(new AuthInterceptor(new StaticTokenVerifier(properties)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get(url()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40101));
        verify(queryService, times(0)).aggregate(any(MetricQueryRequest.class));
    }

    @Test
    @DisplayName("token 开启 + 正确 Bearer：放行 code=0")
    void tokenEnabledAcceptsCorrectBearer() throws Exception {
        stubOk();
        VeritasProperties properties = new VeritasProperties();
        properties.getSecurity().getToken().setEnabled(true);
        properties.getSecurity().getToken().setValue("secret");
        mockMvc = MockMvcBuilders
                .standaloneSetup(new MetricQueryController(queryService))
                .addInterceptors(new AuthInterceptor(new StaticTokenVerifier(properties)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get(url()).header("Authorization", "Bearer secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    @DisplayName("限流触发：QPS=1 打满，第二次 42901")
    void rateLimitRejectsSecondCall() throws Exception {
        stubOk();
        // 独立 stub 路径隔离统计（FlowRule 的资源计数全局持续，复用 query 路径会被
        // 前序用例的 entry 占额度）
        FlowRule rule = new FlowRule("/api/stub/guard")
                .setCount(1)
                .setGrade(RuleConstant.FLOW_GRADE_QPS);
        FlowRuleManager.loadRules(List.of(rule));
        MockMvc stubMvc = MockMvcBuilders
                .standaloneSetup(new GuardStubController())
                .addInterceptors(new RateLimitInterceptor(new SentinelGuard()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        stubMvc.perform(get("/api/stub/guard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        stubMvc.perform(get("/api/stub/guard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(42901))
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("限流")));
        assertThat(FlowRuleManager.getRules()).hasSize(1);
    }

    /**
     * 限流用例专用隔离路径（仅本类使用，资源统计不与真实 API 路径互扰）。
     */
    @org.springframework.web.bind.annotation.RestController
    static class GuardStubController {

        @org.springframework.web.bind.annotation.GetMapping("/api/stub/guard")
        public org.springframework.http.ResponseEntity<com.veritas.common.ApiResponse<String>> ping() {
            return org.springframework.http.ResponseEntity.ok(
                    com.veritas.common.ApiResponse.success("ok", ""));
        }
    }
}
