package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

/**
 * 聚合方式（spec metric-query 口径路由①：计数/均值类——counter 已差值为
 * 区间增量，聚合侧无需处理累计值）。
 */
public enum Agg {

    SUM,
    AVG,
    MAX,
    COUNT;

    /**
     * 解析聚合参数（大小写不敏感；缺省 sum——controller 层契约）；不支持 → 40001 指明字段。
     */
    public static Agg parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return SUM;
        }
        try {
            return Agg.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [agg] 不支持: " + raw);
        }
    }
}
