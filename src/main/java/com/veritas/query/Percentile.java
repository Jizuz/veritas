package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.util.Locale;

/**
 * 分位数档位（design API 契约）：p50/p90/p99——指定则切换事件明细口径
 * （percentile-mapping 配置路由 + ES percentiles 聚合，A2 对拍口径）。
 */
public enum Percentile {

    P50("p50", 50.0),
    P90("p90", 90.0),
    P99("p99", 99.0);

    private final String apiName;
    private final double value;

    Percentile(String apiName, double value) {
        this.apiName = apiName;
        this.value = value;
    }

    /**
     * ES percentiles 聚合的 percents 数值。
     */
    public double value() {
        return value;
    }

    /**
     * 契约对外名（p50/p90/p99）。
     */
    public String apiName() {
        return apiName;
    }

    /**
     * 解析 percentile 参数（大小写不敏感；null/缺省返回 null 走指标口径）；非法 → 40001。
     */
    public static Percentile parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (Percentile percentile : values()) {
            if (percentile.apiName.equals(normalized)) {
                return percentile;
            }
        }
        throw new BizException(ErrorCode.BAD_PARAM,
                "参数非法: 字段 [percentile] 不支持: " + raw + "（支持 p50/p90/p99）");
    }
}
