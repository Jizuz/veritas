package com.veritas.store;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.common.ComponentChecker;
import java.io.IOException;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * ES 启动初始化（design 存储设计 §模板/ILM）：
 * ping → 幂等创建 ILM 策略 `mon-metric-ilm`（15 天删除）与索引模板
 * `mon-metric-template`（匹配 mon-metric-*，显式字段映射，labels 白名单子字段 + dynamic:false）。
 * PUT 语义天然幂等，重复执行（二次启动）不报错。
 * 模板/ILM 用 RestClient 原生 JSON（8.13 类型化 API 的 settings 不含
 * index.lifecycle.name——lifecycle() 指向 DataStreamLifecycle，故走原始请求）。
 */
@Component
@Order(2)
public class EsBootstrap implements ComponentChecker {

  public static final String TEMPLATE_NAME = "mon-metric-template";
  public static final String ILM_NAME = "mon-metric-ilm";
  public static final String INDEX_PATTERN = "mon-metric-*";
  public static final String RETENTION = "15d";

  private static final Logger log = LoggerFactory.getLogger(EsBootstrap.class);

  private static final String ILM_JSON = """
      {
        "policy": {
          "phases": {
            "hot": {"min_age": "0ms", "actions": {"set_priority": {"priority": 100}}},
            "delete": {"min_age": "%s", "actions": {"delete": {}}}
          }
        }
      }
      """.formatted(RETENTION);

  private static final String TEMPLATE_JSON = """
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
            "dynamic": false,
            "properties": {
              "ts": {"type": "date"},
              "app": {"type": "keyword"},
              "instance": {"type": "keyword"},
              "metric": {"type": "keyword"},
              "labels_hash": {"type": "keyword"},
              "kind": {"type": "keyword"},
              "value": {"type": "double"},
              "labels": {
                "dynamic": false,
                "properties": {
                  "tool": {"type": "keyword"},
                  "provider": {"type": "keyword"},
                  "model": {"type": "keyword"},
                  "intent_kind": {"type": "keyword"},
                  "error_type": {"type": "keyword"},
                  "kind": {"type": "keyword"},
                  "result": {"type": "keyword"},
                  "layer": {"type": "keyword"},
                  "instance": {"type": "keyword"}
                }
              }
            }
          }
        }
      }
      """.formatted(INDEX_PATTERN, ILM_NAME);

  private final ElasticsearchClient client;
  private final RestClient restClient;

  public EsBootstrap(ElasticsearchClient client, RestClient restClient) {
    this.client = client;
    this.restClient = restClient;
  }

  @Override
  public String name() {
    return "elasticsearch";
  }

  @Override
  public void check() throws Exception {
    // 注意：8.x Java client 的 ping() 返回 BooleanResponse（对象），须取 .value() 判定
    if (!Boolean.TRUE.equals(client.ping().value())) {
      throw new IOException("ES ping 失败");
    }
    putJson("/_ilm/policy/" + ILM_NAME, ILM_JSON);
    putJson("/_index_template/" + TEMPLATE_NAME, TEMPLATE_JSON);
    log.info("ES ready, template '{}' and ILM '{}' ensured (retention {})",
        TEMPLATE_NAME, ILM_NAME, RETENTION);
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
