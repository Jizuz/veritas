package com.veritas;

import com.veritas.discovery.DiscoveryHealthChecker;
import com.veritas.mq.MqBootstrap;
import com.veritas.store.EsBootstrap;
import com.veritas.store.RedisBootstrap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * 上下文加载冒烟测试（test profile：外部组件连接全部禁用，自检组件 mock）。
 * rocketmq.name-server 留空 → MqBootstrap 条件装配不生效。
 */
@SpringBootTest(properties = {
    "spring.profiles.active=test",
    "veritas.selfcheck.enabled=true"
})
class VeritasApplicationTests {

  @MockBean
  DiscoveryHealthChecker discoveryHealthChecker;

  @MockBean
  EsBootstrap esBootstrap;

  @MockBean
  RedisBootstrap redisBootstrap;

  @MockBean
  MqBootstrap mqBootstrap;

  @Test
  @DisplayName("应用上下文加载成功（自检组件已 mock，test profile 无外部依赖）")
  void contextLoads() {}
}
