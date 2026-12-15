package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 慢指标注册表单元测试（spec slow-metric-aggregation）：
 * 指标名解析、默认聚合、维度白名单、未登记指标返回空。
 */
class SlowMetricRegistryTest {

    @Test
    @DisplayName("已登记的评测指标解析出索引与值字段")
    void registered_eval_metric_resolves() {
        SlowMetricRegistry.SlowMetric metric = SlowMetricRegistry
                .find("evaluator_answer_accuracy").orElseThrow();
        assertThat(metric.indexPattern()).isEqualTo("mon-eval-*");
        assertThat(metric.valueField()).isEqualTo("accuracy_score");
        assertThat(metric.defaultAgg()).isEqualTo(Agg.AVG);
        assertThat(metric.requireStatusOk()).isTrue();
    }

    @Test
    @DisplayName("已登记的反馈指标解析出索引与值字段")
    void registered_feedback_metric_resolves() {
        SlowMetricRegistry.SlowMetric metric = SlowMetricRegistry
                .find("feedback_satisfaction_score").orElseThrow();
        assertThat(metric.indexPattern()).isEqualTo("mon-feedback-*");
        assertThat(metric.valueField()).isEqualTo("score");
        assertThat(metric.requireStatusOk()).isFalse();
        assertThat(metric.dimensionKeys()).contains("intent_kind", "target", "rating");
    }

    @Test
    @DisplayName("未登记指标返回空（走既有指标增量路径）")
    void unknown_metric_absent() {
        assertThat(SlowMetricRegistry.find("yibot_tokens_total")).isEmpty();
        assertThat(SlowMetricRegistry.find("")).isEmpty();
        assertThat(SlowMetricRegistry.find(null)).isEmpty();
    }

    @Test
    @DisplayName("缺省聚合：慢指标 avg，其余 sum")
    void default_agg_by_metric() {
        assertThat(SlowMetricRegistry.defaultAgg("evaluator_hallucination_rate"))
                .isEqualTo(Agg.AVG);
        assertThat(SlowMetricRegistry.defaultAgg("yibot_tokens_total"))
                .isEqualTo(Agg.SUM);
    }

    @Test
    @DisplayName("评测五维与反馈两指标全部登记（design §3.2 E 组口径）")
    void all_expected_metrics_registered() {
        assertThat(SlowMetricRegistry.registeredMetrics()).contains(
                "evaluator_answer_accuracy",
                "evaluator_hallucination_rate",
                "evaluator_explainability_pass_rate",
                "evaluator_goal_deviation_rate",
                "evaluator_tool_selection_accuracy",
                "feedback_satisfaction_score");
    }
}
