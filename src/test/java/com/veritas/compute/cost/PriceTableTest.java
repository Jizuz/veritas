package com.veritas.compute.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.OptionalDouble;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 单价表校验全场景（llm-cost-derivation「异常场景」）：合法加载 / 负数 / 非数值 /
 * 未知 kind / 重复键 全部拒绝；未知 provider → empty（单价缺失语义，不抛）。
 */
class PriceTableTest {

    private static final String VALID = """
            {"openai":{"prompt":0.002,"completion":0.008},"deepseek":{"prompt":0.001,"completion":0.002}}
            """;

    @Test
    @DisplayName("合法 JSON：两个 provider 的 prompt/completion 单价均可精确读取")
    void validJsonLoadsProviderKinds() {
        PriceTable table = PriceTable.parse(VALID);
        assertThat(table.rateFor("openai", "prompt")).isEqualTo(OptionalDouble.of(0.002));
        assertThat(table.rateFor("openai", "completion")).isEqualTo(OptionalDouble.of(0.008));
        assertThat(table.rateFor("deepseek", "prompt")).isEqualTo(OptionalDouble.of(0.001));
        assertThat(table.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("负数单价：拒绝加载（IllegalArgumentException）")
    void negativeRateRejected() {
        assertThatThrownBy(() -> PriceTable.parse("{\"openai\":{\"prompt\":-0.001}}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("非数值单价（字符串/对象）：拒绝加载")
    void nonNumericRateRejected() {
        assertThatThrownBy(() -> PriceTable.parse("{\"openai\":{\"prompt\":\"cheap\"}}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PriceTable.parse("{\"openai\":\"flat\"}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("未知 kind 键：拒绝加载（口径固化，防拼写漂移）")
    void unknownKindRejected() {
        assertThatThrownBy(() -> PriceTable.parse("{\"openai\":{\"promt\":0.002}}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("重复 provider 键：拒绝加载（strict duplicate detection）")
    void duplicateProviderKeyRejected() {
        assertThatThrownBy(() -> PriceTable.parse(
                "{\"openai\":{\"prompt\":0.002},\"openai\":{\"prompt\":0.004}}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("未知 provider / kind：empty（单价缺失计数语义，不抛）")
    void unknownProviderOrKindYieldsEmpty() {
        PriceTable table = PriceTable.parse(VALID);
        assertThat(table.rateFor("unknown", "prompt")).isEmpty();
        assertThat(table.rateFor("openai", "total")).isEmpty();
    }

    @Test
    @DisplayName("null/空白 JSON：空表（dataId 未配置降级语义）")
    void nullJsonYieldsEmptyTable() {
        assertThat(PriceTable.parse(null).size()).isZero();
        assertThat(PriceTable.parse("  ").size()).isZero();
    }
}
