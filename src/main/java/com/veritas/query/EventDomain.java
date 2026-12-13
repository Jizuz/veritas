package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

/**
 * 事件明细域枚举（spec event-detail-search 输入定义）：
 * request/tool/llm/audit/feedback/rag/eval 七域，按 {@code mon-{domain}-*}
 * 索引前缀路由（写入方为后续变更交付，本能力只读消费）。
 *
 * <p>新增事件域 = 新枚举值 + 新索引前缀约定，查询契约不变（spec 兼容与灰度规则）。
 */
public enum EventDomain {

    REQUEST("request"),
    TOOL("tool"),
    LLM("llm"),
    AUDIT("audit"),
    FEEDBACK("feedback"),
    RAG("rag"),
    EVAL("eval");

    private final String name;

    EventDomain(String name) {
        this.name = name;
    }

    /**
     * 域名（API 参数值，全小写）。
     */
    public String apiName() {
        return name;
    }

    /**
     * 该域的 ES 索引通配（按日/滚动滚动均可覆盖）。
     */
    public String indexPattern() {
        return "mon-" + name + "-*";
    }

    /**
     * 解析 API 参数（大小写不敏感）；null/空白/未知 → 40001 指明字段。
     */
    public static EventDomain parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [domain] 缺失");
        }
        try {
            return EventDomain.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 未知事件域 [domain=" + raw.trim() + "]（支持 request/tool/llm/"
                            + "audit/feedback/rag/eval）");
        }
    }
}
