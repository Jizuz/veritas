package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Interval 解析契约：四档大小写不敏感、缺省 1m、非法 40001 指明字段。
 */
class IntervalTest {

    @Test
    @DisplayName("四档解析 + esFixedInterval/apiName 固化防漂移")
    void parsesFourBuckets() {
        assertThat(Interval.parse("1m")).isEqualTo(Interval.MIN_1);
        assertThat(Interval.parse("5m")).isEqualTo(Interval.MIN_5);
        assertThat(Interval.parse("1h")).isEqualTo(Interval.HOUR_1);
        assertThat(Interval.parse("1d")).isEqualTo(Interval.DAY_1);
        assertThat(Interval.MIN_1.esFixedInterval()).isEqualTo("1m");
        assertThat(Interval.DAY_1.esFixedInterval()).isEqualTo("1d");
        assertThat(Interval.HOUR_1.apiName()).isEqualTo("1h");
    }

    @Test
    @DisplayName("大小写与空白容错：' 5M ' → MIN_5")
    void caseAndWhitespaceInsensitive() {
        assertThat(Interval.parse(" 5M ")).isEqualTo(Interval.MIN_5);
        assertThat(Interval.parse("1H")).isEqualTo(Interval.HOUR_1);
    }

    @Test
    @DisplayName("缺省：null/blank → 1m（分钟层精度）")
    void defaultsToMinute() {
        assertThat(Interval.parse(null)).isEqualTo(Interval.MIN_1);
        assertThat(Interval.parse("")).isEqualTo(Interval.MIN_1);
        assertThat(Interval.parse("  ")).isEqualTo(Interval.MIN_1);
    }

    @Test
    @DisplayName("非法档位 → 40001 且 msg 指明 interval 字段")
    void rejectsUnsupported() {
        assertThatThrownBy(() -> Interval.parse("2m"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("interval")
                .hasMessageContaining("2m");
        assertThatThrownBy(() -> Interval.parse("30s"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(ErrorCode.BAD_PARAM.code());
    }
}
