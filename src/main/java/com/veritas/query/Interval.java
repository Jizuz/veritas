package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.util.Locale;

/**
 * 序列查询分桶粒度（design API 契约 /api/metrics/series）：1m/5m/1h/1d 四档。
 *
 * <p>缺省 1m（对齐 spec「分钟级趋势」两层精度中的分钟层）。
 */
public enum Interval {

    MIN_1("1m"),
    MIN_5("5m"),
    HOUR_1("1h"),
    DAY_1("1d");

    private final String esFixedInterval;

    Interval(String esFixedInterval) {
        this.esFixedInterval = esFixedInterval;
    }

    /**
     * ES date_histogram fixed_interval 字符串（与枚举名同形，显式固化防漂移）。
     */
    public String esFixedInterval() {
        return esFixedInterval;
    }

    /**
     * 契约对外名（1m/5m/1h/1d，响应 data.interval 回显）。
     */
    public String apiName() {
        return esFixedInterval;
    }

    /**
     * 解析 interval 参数（大小写不敏感；缺省 1m）；不支持 → 40001 指明字段。
     */
    public static Interval parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return MIN_1;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (Interval interval : values()) {
            if (interval.esFixedInterval.equals(normalized)) {
                return interval;
            }
        }
        throw new BizException(ErrorCode.BAD_PARAM,
                "参数非法: 字段 [interval] 不支持: " + raw + "（支持 1m/5m/1h/1d）");
    }
}
