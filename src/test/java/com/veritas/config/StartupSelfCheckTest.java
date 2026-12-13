package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.veritas.common.ComponentChecker;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * 启动 fail-fast 自检单测（design「生产级加固设计」）：
 * 任一组件检查失败必须终止启动；全部通过放行；按注入顺序执行。
 */
class StartupSelfCheckTest {

  private final ComponentChecker nacos = checker("nacos");
  private final ComponentChecker es = checker("es");
  private final ComponentChecker redis = checker("redis");
  private final ComponentChecker mq = checker("rocketmq");

  @Test
  @DisplayName("任一组件检查失败 → 自检抛 IllegalStateException 并携带组件名（fail-fast）")
  void anyFailureAbortsStartup() throws Exception {
    doThrow(new IOException("connect refused")).when(es).check();

    StartupSelfCheck selfCheck =
        new StartupSelfCheck(List.of(nacos, es, redis, mq));

    assertThatThrownBy(() -> selfCheck.run(null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("es")
        .hasMessageContaining("connect refused");
  }

  @Test
  @DisplayName("全部组件通过 → 不抛异常（启动放行）")
  void allPassedStartsNormally() {
    StartupSelfCheck selfCheck =
        new StartupSelfCheck(List.of(nacos, es, redis, mq));

    assertThatCode(() -> selfCheck.run(null)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("自检按 Nacos→ES→Redis→RocketMQ 注入顺序执行")
  void checkersRunInOrder() throws Exception {
    StartupSelfCheck selfCheck =
        new StartupSelfCheck(List.of(nacos, es, redis, mq));

    selfCheck.run(null);

    InOrder order = inOrder(nacos, es, redis, mq);
    order.verify(nacos).check();
    order.verify(es).check();
    order.verify(redis).check();
    order.verify(mq).check();
    verify(es, times(1)).check();
  }

  private static ComponentChecker checker(String name) {
    ComponentChecker checker = mock(ComponentChecker.class);
    org.mockito.Mockito.when(checker.name()).thenReturn(name);
    return checker;
  }
}
