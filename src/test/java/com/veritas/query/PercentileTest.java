package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Percentile 解析契约：三档、null 缺省走指标口径、非法 40001 指明字段。
 */
class PercentileTest {

    @Test
    @DisplayName("三档解析 + percents 数值（ES 聚合入参）")
    void parsesThreeLevels() {
        assertThat(Percentile.parse("p50")).isEqualTo(Percentile.P50);
        assertThat(Percentile.parse("p90")).isEqualTo(Percentile.P90);
        assertThat(Percentile.parse("p99")).isEqualTo(Percentile.P99);
        assertThat(Percentile.P50.value()).isEqualTo(50.0);
        assertThat(Percentile.P99.value()).isEqualTo(99.0);
        assertThat(Percentile.P90.apiName()).isEqualTo("p90");
    }

    @Test
    @DisplayName("缺省：null/blank → null（走指标增量文档口径）")
    void defaultsToNull() {
        assertThat(Percentile.parse(null)).isNull();
        assertThat(Percentile.parse("")).isNull();
    }

    @Test
    @DisplayName("非法档位 p95 → 40001 且 msg 指明 percentile 字段")
    void rejectsUnsupported() {
        assertThatThrownBy(() -> Percentile.parse("p95"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("percentile")
                .hasMessageContaining("p95");
        assertThatThrownBy(() -> Percentile.parse("median"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(ErrorCode.BAD_PARAM.code());
    }
}
