package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * VeritasProperties 覆盖绑定验证（design"全配置化"——外部属性可覆盖任何默认，
 * 存储迁移/灰度节奏"改配置不改代码"）。
 */
@SpringBootTest(properties = "spring.profiles.active=test")
@TestPropertySource(
    properties = {
      "veritas.scrape.enabled=false",
      "veritas.scrape.interval=15s",
      "veritas.scrape.targets=demo:8080,apisix:19080",
      "veritas.cost.rates-data-id=veritas-cost-rates-dev"
    })
class VeritasPropertiesOverrideTest {

  @Autowired
  private VeritasProperties props;

  @Test
  @DisplayName("外部属性覆盖：开关/周期/静态目标/dataId")
  void overridesApplied() {
    assertThat(props.getScrape().isEnabled()).isFalse();
    assertThat(props.getScrape().getInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(props.getScrape().getTargets())
        .containsExactlyInAnyOrder("demo:8080", "apisix:19080");
    assertThat(props.getCost().getRatesDataId()).isEqualTo("veritas-cost-rates-dev");
  }
}
