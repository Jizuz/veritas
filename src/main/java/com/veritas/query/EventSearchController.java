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
 * 事件明细检索 API（spec event-detail-search 契约）：
 * GET /api/events/search?domain=&from=&to=&trace_id=&dims=k=v&page=&size=
 * —— 响应统一包装 {code,msg,data,trace_id}；items 为事件 _source 透传
 * （ts 倒序 + 分页 {total,items}），供监控大盘下钻与三向关联排障。
 *
 * <p>参数校验失败 40001（msg 指明字段）；domain 必填（7 域之一，大小写不敏感）；
 * page 缺省 1、size 缺省 20（上限 100，深分页超限拒绝）；鉴权/限流为任务 17 防护链。
 */
@RestController
public class EventSearchController {

    public static final String PATH = "/api/events/search";
    /**
     * 分页缺省值（spec 输入定义：页码/页大小可选有单页上限）。
     */
    static final int DEFAULT_PAGE = 1;
    static final int DEFAULT_SIZE = 20;

    private final EventSearchService service;

    public EventSearchController(EventSearchService service) {
        this.service = service;
    }

    /**
     * domain 必填；from/to 为 epoch millis 字符串（自行解析以 40001 指明字段，
     * 不走 400 类型不匹配）；trace_id 精确反查可选；dims 为 k=v 多值列表
     * （低基数维度 tool/error_type/result/provider/kind 等顶层字段）。
     */
    @GetMapping(PATH)
    public ResponseEntity<ApiResponse<EventSearchResult>> search(
            @RequestParam String domain,
            @RequestParam String from,
            @RequestParam String to,
            @RequestParam(required = false) String trace_id,
            @RequestParam(required = false) List<String> dims,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        EventDomain eventDomain = EventDomain.parse(domain);
        EventSearchRequest request = new EventSearchRequest(eventDomain,
                parseMillis("from", from), parseMillis("to", to),
                trace_id == null ? null : trace_id.trim(),
                parseDims(dims),
                parseInt("page", page, DEFAULT_PAGE),
                parseInt("size", size, DEFAULT_SIZE));
        return ResponseEntity.ok(ApiResponse.success(service.search(request), traceId()));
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

    private static int parseInt(String field, String raw, int defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 字段 [" + field + "] 非正整数: " + raw);
        }
    }

    private static Map<String, String> parseDims(List<String> dims) {
        Map<String, String> map = new LinkedHashMap<>();
        if (dims == null) {
            return map;
        }
        for (String item : dims) {
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "参数非法: 字段 [dims] 须为 k=v 形式: " + item);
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
