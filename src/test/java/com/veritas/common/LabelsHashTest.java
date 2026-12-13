package com.veritas.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.veritas.scrape.parser.MetricParser;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LabelsHash 单元测试：确定性（插入序无关）、区分性（值变 hash 变）、
 * 与采集侧 MetricParser 算法一致（查询侧重建 key 不漂移）。
 */
class LabelsHashTest {

    @Test
    @DisplayName("同 label 集不同插入序 hash 一致（确定性幂等键）")
    void orderIndependent() {
        Map<String, String> one = new LinkedHashMap<>();
        one.put("tool", "code");
        one.put("provider", "openai");
        Map<String, String> two = new LinkedHashMap<>();
        two.put("provider", "openai");
        two.put("tool", "code");
        assertThat(LabelsHash.of(one)).isEqualTo(LabelsHash.of(two));
    }

    @Test
    @DisplayName("label 值变化 hash 随之变化（区分性）")
    void valueSensitive() {
        assertThat(LabelsHash.of(Map.of("tool", "code")))
                .isNotEqualTo(LabelsHash.of(Map.of("tool", "chat")));
    }

    @Test
    @DisplayName("与 MetricParser.labelsHashOf 算法一致（含空集）")
    void parserCompatible() {
        Map<String, String> labels = Map.of("provider", "openai", "kind", "prompt");
        assertThat(LabelsHash.of(labels)).isEqualTo(MetricParser.labelsHashOf(labels));
        assertThat(LabelsHash.of(Map.of()))
                .isEqualTo(MetricParser.labelsHashOf(Map.of()))
                .isNotBlank();
    }

    @Test
    @DisplayName("hash 形态：16 位小写 hex")
    void hex16Format() {
        assertThat(LabelsHash.of(Map.of("tool", "code"))).matches("[0-9a-f]{16}");
    }
}
