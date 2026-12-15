package com.veritas.store;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.common.ComponentChecker;
import com.veritas.config.VeritasProperties;
import com.veritas.query.EventDomain;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 事件域索引模板与 ILM 自举（spec slow-metric-aggregation / design §8.1）。
 *
 * <p>本仓既有 {@link EsBootstrap} 只为 {@code mon-metric-*} 建模板与 ILM；
 * 事件域七类索引（请求/工具/LLM/审计/检索/反馈/评测）此前**无模板、无 ILM**——
 * 写入方落库将走 ES 动态映射（字段类型随写入方实现漂移），且索引永不删除，
 * 与 design §8.1 的分层留存（反馈 90 天 / 评测 180 天 / 其余 30 天）冲突。
 *
 * <p>启动自举：{@code PUT /_index_template/mon-{domain}-template} +
 * {@code PUT /_ilm/policy/mon-{domain}-ilm}（PUT 语义天然幂等，二次启动不报错）。
 *
 * <p>映射策略：显式登记该域的权威字段（类型固定 → 聚合口径稳定），
 * {@code dynamic=true} 让写入方的旁路字段不致整批失败（观测失败不阻断业务）。
 * 前提是**单写入方纪律**：一域一写入方（feedback←YiBot，eval←offline-evaluator）。
 */
@Component
@Order(3)
public class EventIndexBootstrap implements ComponentChecker {

  /** 模板名后缀（mon-{domain}-template）。 */
  public static final String TEMPLATE_SUFFIX = "-template";
  /** ILM 策略名后缀（mon-{domain}-ilm）。 */
  public static final String ILM_SUFFIX = "-ilm";

  private static final Logger LOG = LoggerFactory.getLogger(EventIndexBootstrap.class);

  /** 各域登记字段（field → ES 类型）：显式映射，聚合口径稳定。 */
  private static final Map<EventDomain, Map<String, String>> DOMAIN_FIELDS = buildFields();

  private final ElasticsearchClient client;
  private final RestClient restClient;
  private final VeritasProperties properties;

  public EventIndexBootstrap(ElasticsearchClient client, RestClient restClient,
                             VeritasProperties properties) {
    this.client = client;
    this.restClient = restClient;
    this.properties = properties;
  }

  private static Map<EventDomain, Map<String, String>> buildFields() {
    Map<EventDomain, Map<String, String>> map = new LinkedHashMap<>();
    map.put(EventDomain.REQUEST, fields(
        "duration_ms", "long", "status", "integer", "path", "keyword", "client", "keyword"));
    map.put(EventDomain.TOOL, fields(
        "tool", "keyword", "result", "keyword", "duration_ms", "long",
        "error_type", "keyword"));
    map.put(EventDomain.LLM, fields(
        "provider", "keyword", "model", "keyword", "duration_ms", "long",
        "first_token_ms", "long", "prompt_tokens", "long", "completion_tokens", "long"));
    map.put(EventDomain.AUDIT, fields(
        "action", "keyword", "result", "keyword", "reason", "keyword"));
    map.put(EventDomain.RAG, fields(
        "query_digest", "keyword", "hit_count", "integer", "duration_ms", "long",
        "doc_group", "keyword"));
    map.put(EventDomain.FEEDBACK, fields(
        "session_id", "keyword", "user_hash", "keyword", "target", "keyword",
        "rating", "keyword", "score", "integer", "like", "integer", "tags", "keyword",
        "agent", "keyword", "intent_kind", "keyword", "result", "keyword"));
    map.put(EventDomain.EVAL, fields(
        "eval_date", "keyword", "session_id", "keyword", "user_hash", "keyword",
        "intent_kind", "keyword", "agent", "keyword", "sample_source", "keyword",
        "judge_model", "keyword", "judge_prompt_version", "keyword", "status", "keyword",
        "accuracy_score", "double", "hallucination_ratio", "double",
        "explainability_passed", "integer", "goal_deviated", "integer",
        "tool_selection_correct", "integer",
        // 与 offline-evaluator 的 DOC_FIELDS 逐字对齐（改动须两仓同步）
        "retrieval_mode", "keyword", "dimension_status", "keyword",
        "reasons", "text", "duration_ms", "long"));
    return map;
  }

  private static Map<String, String> fields(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  @Override
  public String name() {
    return "event-index";
  }

  @Override
  public void check() throws Exception {
    if (!Boolean.TRUE.equals(client.ping().value())) {
      throw new IOException("ES ping 失败");
    }
    // 先全量校验留存天数（fail-fast 先于任何写入——非法配置不留半套索引结构）
    for (EventDomain domain : EventDomain.values()) {
      int days = retentionDays(domain);
      if (days <= 0) {
        // 配置非法即启动失败（fail-fast）——留存 0 天会立刻删除当日索引
        throw new IllegalStateException(
            "事件域 [" + domain.apiName() + "] 留存天数非法: " + days + "（须 > 0）");
      }
    }
    for (EventDomain domain : EventDomain.values()) {
      int days = retentionDays(domain);
      putJson("/_ilm/policy/" + ilmName(domain), ilmJson(days));
      putJson("/_index_template/" + templateName(domain), templateJson(domain, days));
    }
    LOG.info("事件域索引模板与 ILM 已确保（{} 域）", EventDomain.values().length);
  }

  /**
   * 某域的留存天数（配置优先，缺省对齐 design §8.1）。
   */
  public int retentionDays(EventDomain domain) {
    return properties.getStore().getEvent().retentionDays(domain.apiName());
  }

  /**
   * 模板名（mon-{domain}-template）。
   */
  public static String templateName(EventDomain domain) {
    return "mon-" + domain.apiName() + TEMPLATE_SUFFIX;
  }

  /**
   * ILM 策略名（mon-{domain}-ilm）。
   */
  public static String ilmName(EventDomain domain) {
    return "mon-" + domain.apiName() + ILM_SUFFIX;
  }

  private String ilmJson(int days) {
    return """
        {
          "policy": {
            "phases": {
              "hot": {"min_age": "0ms", "actions": {"set_priority": {"priority": 100}}},
              "delete": {"min_age": "%dd", "actions": {"delete": {}}}
            }
          }
        }
        """.formatted(days);
  }

  private String templateJson(EventDomain domain, int days) {
    StringBuilder properties = new StringBuilder();
    properties.append("\"ts\": {\"type\": \"date\"},")
        .append("\"event\": {\"type\": \"keyword\"},")
        .append("\"app\": {\"type\": \"keyword\"},")
        .append("\"trace_id\": {\"type\": \"keyword\"}");
    for (Map.Entry<String, String> entry : DOMAIN_FIELDS
        .getOrDefault(domain, Map.of()).entrySet()) {
      properties.append(",").append("\"").append(entry.getKey())
          .append("\": {\"type\": \"").append(entry.getValue()).append("\"}");
    }
    return """
        {
          "index_patterns": ["%s"],
          "priority": 100,
          "template": {
            "settings": {
              "index.lifecycle.name": "%s",
              "index.number_of_shards": "1",
              "index.number_of_replicas": "1",
              "index.refresh_interval": "30s"
            },
            "mappings": {
              "dynamic": true,
              "properties": {%s}
            }
          }
        }
        """.formatted("mon-" + domain.apiName() + "-*", ilmName(domain), properties);
  }

  private void putJson(String endpoint, String json) throws IOException {
    Request request = new Request("PUT", endpoint);
    request.setJsonEntity(json);
    Response response = restClient.performRequest(request);
    int status = response.getStatusLine().getStatusCode();
    if (status < 200 || status >= 300) {
      throw new IOException("ES 请求失败 [" + endpoint + "] HTTP " + status);
    }
  }
}
