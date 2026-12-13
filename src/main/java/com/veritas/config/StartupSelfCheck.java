package com.veritas.config;

import com.veritas.common.ComponentChecker;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动 fail-fast 自检（design「生产级加固设计」）：
 * 按注入顺序（@Order：Nacos→ES→Redis→RocketMQ）逐组件检查，
 * 任一失败抛 IllegalStateException 终止启动——部署侧即时感知，避免"半瘫实例"上线。
 */
@Component
@ConditionalOnProperty(
    name = "veritas.selfcheck.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class StartupSelfCheck implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(StartupSelfCheck.class);

  private final List<ComponentChecker> checkers;

  public StartupSelfCheck(List<ComponentChecker> checkers) {
    // List 注入已按 @Order 排序
    this.checkers = checkers;
  }

  @Override
  public void run(ApplicationArguments args) {
    for (ComponentChecker checker : checkers) {
      try {
        checker.check();
        log.info("[selfcheck] component '{}' OK", checker.name());
      } catch (Exception e) {
        throw new IllegalStateException(
            "启动自检失败: 组件 [" + checker.name() + "] " + e.getMessage(), e);
      }
    }
    log.info("[selfcheck] all components ready, veritas startup continues");
  }
}
