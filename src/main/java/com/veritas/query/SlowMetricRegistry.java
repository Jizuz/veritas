package com.veritas.query;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 慢指标口径注册表（spec slow-metric-aggregation）。
 *
 * <p>③ 档慢指标（评测五维 + 反馈满意度）的原始事实落在事件明细索引
 * （{@code mon-eval-*} / {@code mon-feedback-*}），本注册表把"指标名 → 索引 / 值字段 /
 * 默认聚合 / 允许维度键"固化在服务端——**口径唯一**，前端零口径逻辑。
 *
 * <p>未登记的指标名走既有 {@code mon-metric-*} 增量文档路径（行为完全不变，
 * 灰度安全）。注册表为静态常量：可评审、可回归、口径不随运行时漂移。
 */
public final class SlowMetricRegistry {

  /**
   * 慢指标口径登记。
   *
   * @param metric          指标名（design §3.2 字典口径）
   * @param indexPattern    事件索引通配
   * @param valueField      参与聚合的数值字段
   * @param defaultAgg      默认聚合方式（缺省 agg 时生效）
   * @param dimensionKeys   允许的维度过滤键（白名单——防高基数钻取）
   * @param requireStatusOk 是否只聚合 status=ok 的文档（评测域：失败样本不稀释指标）
   */
  public record SlowMetric(String metric, String indexPattern, String valueField,
                            Agg defaultAgg, Set<String> dimensionKeys,
                            boolean requireStatusOk) {

    /** 维度白名单不可变拷贝。 */
    public SlowMetric {
      dimensionKeys = Set.copyOf(dimensionKeys);
    }
  }

  private static final Set<String> EVAL_DIMENSIONS = Set.of(
      "intent_kind", "agent", "sample_source", "judge_prompt_version", "eval_date");

  private static final Set<String> FEEDBACK_DIMENSIONS = Set.of(
      "intent_kind", "agent", "target", "rating", "tags", "result");

  private static final Map<String, SlowMetric> REGISTRY = build();

  private SlowMetricRegistry() {
  }

  private static Map<String, SlowMetric> build() {
    Map<String, SlowMetric> map = new LinkedHashMap<>();
    // ---- 评测五维（design §3.2 E 组：③ 档慢指标，T+1）----
    map.put("evaluator_answer_accuracy",
        new SlowMetric("evaluator_answer_accuracy", "mon-eval-*", "accuracy_score",
            Agg.AVG, EVAL_DIMENSIONS, true));
    map.put("evaluator_hallucination_rate",
        new SlowMetric("evaluator_hallucination_rate", "mon-eval-*", "hallucination_ratio",
            Agg.AVG, EVAL_DIMENSIONS, true));
    map.put("evaluator_explainability_pass_rate",
        new SlowMetric("evaluator_explainability_pass_rate", "mon-eval-*",
            "explainability_passed", Agg.AVG, EVAL_DIMENSIONS, true));
    map.put("evaluator_goal_deviation_rate",
        new SlowMetric("evaluator_goal_deviation_rate", "mon-eval-*", "goal_deviated",
            Agg.AVG, EVAL_DIMENSIONS, true));
    map.put("evaluator_tool_selection_accuracy",
        new SlowMetric("evaluator_tool_selection_accuracy", "mon-eval-*",
            "tool_selection_correct", Agg.AVG, EVAL_DIMENSIONS, true));
    // ---- 反馈满意度（design §3.2 E 组：满意度唯一来源为反馈闭环）----
    map.put("feedback_satisfaction_score",
        new SlowMetric("feedback_satisfaction_score", "mon-feedback-*", "score",
            Agg.AVG, FEEDBACK_DIMENSIONS, false));
    map.put("feedback_like_rate",
        new SlowMetric("feedback_like_rate", "mon-feedback-*", "like",
            Agg.AVG, FEEDBACK_DIMENSIONS, false));
    return Map.copyOf(map);
  }

  /**
   * 按指标名查慢指标口径（未登记 → 空）。
   */
  public static Optional<SlowMetric> find(String metric) {
    if (metric == null || metric.isBlank()) {
      return Optional.empty();
    }
    return Optional.ofNullable(REGISTRY.get(metric.trim()));
  }

  /**
   * 指标缺省聚合方式：慢指标取其登记口径（avg），其余沿用 sum（既有契约）。
   */
  public static Agg defaultAgg(String metric) {
    return find(metric).map(SlowMetric::defaultAgg).orElse(Agg.SUM);
  }

  /**
   * 全部登记的慢指标名（自检与文档生成用）。
   */
  public static Set<String> registeredMetrics() {
    return new LinkedHashSet<>(REGISTRY.keySet());
  }
}
