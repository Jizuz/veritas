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
 * 指标聚合查询 API（design 契约）：
 * GET /api/metrics/query?metric=&from=&to=&agg=&labels=k=v&realtime=
 * —— 响应统一包装 {code,msg,data,trace_id}（trace_id 取 MDC，TraceIdFilter 已置）。
 *
 * <p>参数校验失败 40001（msg 指明字段）；labels 中保留键 {@code app} 提取为
 * 应用维度（路由文档 app 字段 / realtime 定位实时层 key）；鉴权/限流/缓存为
 * 任务 17 防护链。
 */
@RestController
public class MetricQueryController {

    public static final String PATH = "/api/metrics/query";
    /**
     * labels 保留键：路由 app 字段而非 labels map（查询契约不新增参数向后兼容）。
     */
    static final String APP_KEY = "app";

    private final MetricQueryService service;

    public MetricQueryController(MetricQueryService service) {
        this.service = service;
    }

    /**
     * from/to 为 epoch millis 字符串（自行解析以 40001 指明字段，不走 400 类型不匹配）；
     * agg 缺省 sum、realtime 缺省 false、labels 缺省空集。
     */
    @GetMapping(PATH)
    public ResponseEntity<ApiResponse<MetricQueryResult>> query(
            @RequestParam String metric,
            @RequestParam String from,
            @RequestParam String to,
            @RequestParam(required = false) String agg,
            @RequestParam(required = false) List<String> labels,
            @RequestParam(required = false) Boolean realtime) {
        long fromMs = parseMillis("from", from);
        long toMs = parseMillis("to", to);
        Map<String, String> labelMap = parseLabels(labels);
        String app = labelMap.remove(APP_KEY);
        // agg 缺省按指标口径取值：慢指标默认 avg（均值/占比口径），其余沿用 sum
        Agg resolvedAgg = (agg == null || agg.isBlank())
                ? SlowMetricRegistry.defaultAgg(metric)
                : Agg.parse(agg);
        MetricQueryRequest request = new MetricQueryRequest(metric, fromMs, toMs,
                resolvedAgg, labelMap, app, Boolean.TRUE.equals(realtime));
        return ResponseEntity.ok(ApiResponse.success(service.aggregate(request), traceId()));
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

    private static String traceId() {
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        return traceId == null ? "" : traceId;
    }
}
