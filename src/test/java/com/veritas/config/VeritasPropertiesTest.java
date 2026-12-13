package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * VeritasProperties 绑定测试（design 接口契约/配置管理）：
 * 默认值齐全（scrape/labels 白黑名单/percentile-mapping/security token/
 * bulk 阈值/MQ 参数），外部属性可覆盖（全配置化——改配置不改代码）。
 */
@SpringBootTest(properties = "spring.profiles.active=test")
class VeritasPropertiesTest {

  @Autowired
  private VeritasProperties props;

  @Test
  @DisplayName("scrape 默认：enabled=true / interval=30s / timeout=5s / 静态目标空")
  void scrapeDefaults() {
    assertThat(props.getScrape().isEnabled()).isTrue();
    assertThat(props.getScrape().getInterval()).isEqualTo(Duration.ofSeconds(30));
    assertThat(props.getScrape().getTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(props.getScrape().getTargets()).isEmpty();
  }

  @Test
  @DisplayName("label 白名单默认 9 项 / 黑名单默认 4 项（高基数防御）")
  void labelWhitelistBlacklistDefaults() {
    assertThat(props.getLabels().getWhitelist())
        .containsExactlyInAnyOrder(
            "tool", "provider", "model", "intent_kind", "error_type",
            "kind", "result", "layer", "instance");
    assertThat(props.getLabels().getBlacklist())
        .containsExactlyInAnyOrder("uid", "trace_id", "session_id", "mobile");
  }

  @Test
  @DisplayName("percentile-mapping 默认 5 条（口径路由内置默认，可配置扩展）")
  void percentileMappingDefaults() {
    var mapping = props.getQuery().getPercentileMapping();
    assertThat(mapping).hasSize(5);
    assertThat(mapping.get("gateway_e2e_request_duration_seconds").getIndexPrefix())
        .isEqualTo("mon-request-*");
    assertThat(mapping.get("gateway_e2e_request_duration_seconds").getDurationField())
        .isEqualTo("duration_ms");
    assertThat(mapping.get("yibot_sse_first_token_seconds").getDurationField())
        .isEqualTo("first_token_ms");
    assertThat(mapping.get("rag_retrieval_duration_seconds").getIndexPrefix())
        .isEqualTo("mon-rag-*");
  }

  @Test
  @DisplayName("security token 默认关闭 / cost 派生默认开启")
  void securityAndCostDefaults() {
    assertThat(props.getSecurity().getToken().isEnabled()).isFalse();
    assertThat(props.getSecurity().getToken().getValue()).isEmpty();
    assertThat(props.getCost().isEnabled()).isTrue();
    assertThat(props.getCost().getRatesDataId()).isEqualTo("veritas-cost-rates");
  }

  @Test
  @DisplayName("store 默认：bulk 1000 条/5s flush + 内存队列 10000")
  void storeBulkDefaults() {
    assertThat(props.getStore().getBulk().getMaxActions()).isEqualTo(1000);
    assertThat(props.getStore().getBulk().getFlushInterval())
        .isEqualTo(Duration.ofSeconds(5));
    assertThat(props.getStore().getQueueCapacity()).isEqualTo(10_000);
  }

  @Test
  @DisplayName("mq 默认：topic / 消费组")
  void mqDefaults() {
    assertThat(props.getMq().getTopicDelta()).isEqualTo("veritas-metric-delta");
    assertThat(props.getMq().getTopicDlt()).isEqualTo("veritas-metric-dlt");
    assertThat(props.getMq().getConsumerGroup()).isEqualTo("veritas-store-writer");
  }
}
