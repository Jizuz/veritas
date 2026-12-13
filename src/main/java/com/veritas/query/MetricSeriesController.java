package com.veritas.query;

import com.veritas.common.ApiResponse;
import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;
import com.veritas.common.TraceIdFilter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 序列查询 API（design 契约）：
 * GET /api/metrics/series?metric=&from=&to=&interval=&labels=k=v&percentile=
 * —— 响应统一包装 {code,msg,data,trace_id}。
 *
 * <p>percentile 指定 p50/p90/p99 则走事件明细口径（A2）；labels 保留键 {@code app}
 * 提取为应用维度路由文档 app 字段；鉴权/限流/缓存为任务 17 防护链。
 */
@RestController
public class MetricSeriesController {

    public static final String PATH = "/api/metrics/series";
    /**
     * labels 保留键：路由 app 字段而非 labels map（与 query API 同型约定）。
     */
    static final String APP_KEY = "app";

    private final MetricSeriesService service;

    public MetricSeriesController(MetricSeriesService service) {
        this.service = service;
    }

    /**
     * from/to 为 epoch millis 字符串（自行解析以 40001 指明字段）；interval 缺省 1m、
     * percentile 缺省 null（走指标口径）、labels 缺省空集。
     */
    @GetMapping(PATH)
    public ResponseEntity<ApiResponse<MetricSeriesResult>> series(
            @RequestParam String metric,
            @RequestParam String from,
            @RequestParam String to,
            @RequestParam(required = false) String interval,
            @RequestParam(required = false) List<String> labels,
            @RequestParam(required = false) String percentile) {
        long fromMs = parseMillis("from", from);
        long toMs = parseMillis("to", to);
        Map<String, String> labelMap = parseLabels(labels);
        String app = labelMap.remove(APP_KEY);
        MetricSeriesRequest request = new MetricSeriesRequest(metric, fromMs, toMs,
                Interval.parse(interval), labelMap, app, Percentile.parse(percentile));
        return ResponseEntity.ok(ApiResponse.success(service.series(request), traceId()));
    }

    private static String traceId() {
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        return traceId == null ? "" : traceId;
    }

    private static long parseMillis(String field, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [" + field + "] 缺失");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 字段 [" + field + "] 非 epoch millis: " + raw);
        }
    }

    private static Map<String, String> parseLabels(List<String> labels) {
        Map<String, String> map = new LinkedHashMap<>();
        if (labels == null) {
            return map;
        }
        for (String item : labels) {
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: 字段 [labels] 须为 k=v 形式: " + item);
            }
            map.put(item.substring(0, eq), item.substring(eq + 1));
        }
        return map;
    }
}
