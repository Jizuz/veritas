package com.veritas.compute.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.veritas.config.VeritasProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.OptionalDouble;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 单价表提供者（Nacos 动态加载）：启动 getConfig 初始加载 + addListener 注册 + 运行期
 * 回调热刷新；非法更新拒绝生效保持上一版；无 Nacos 空表降级不抛。
 */
@ExtendWith(MockitoExtension.class)
class PriceTableProviderTest {

  private static final String VALID_V1 = "{\"openai\":{\"prompt\":0.002,\"completion\":0.008}}";
  private static final String VALID_V2 = "{\"openai\":{\"prompt\":0.004,\"completion\":0.016}}";
  private static final String INVALID = "{\"openai\":{\"prompt\":-0.001}}";

  @Mock
  private ConfigService configService;

  @Mock
  private ObjectProvider<ConfigService> emptyProvider;

  @Mock
  private ObjectProvider<ConfigService> provider;

  private VeritasProperties properties;
  private SimpleMeterRegistry registry;

  @BeforeEach
  void setUp() {
    properties = new VeritasProperties();
    registry = new SimpleMeterRegistry();
  }

  @Test
  @DisplayName("启动初始加载：getConfig 返回合法 JSON → 表生效且 listener 已注册")
  void initialLoadAndListenerRegistration() throws Exception {
    when(configService.getConfig(eq("veritas-cost-rates"), eq("DEFAULT_GROUP"), anyLong()))
        .thenReturn(VALID_V1);
    when(provider.getIfAvailable()).thenReturn(configService);

    PriceTableProvider tableProvider =
        new PriceTableProvider(properties, provider, registry);

    assertThat(tableProvider.current().rateFor("openai", "prompt"))
        .isEqualTo(OptionalDouble.of(0.002));
    verify(configService).addListener(eq("veritas-cost-rates"), eq("DEFAULT_GROUP"),
        any(Listener.class));
  }

  @Test
  @DisplayName("运行期热刷新：listener 回调新单价 → 下一读取即新表（单价变更不追溯）")
  void listenerUpdateSwapsTable() throws Exception {
    when(configService.getConfig(any(), any(), anyLong())).thenReturn(VALID_V1);
    ArgumentCaptor<Listener> captor = ArgumentCaptor.forClass(Listener.class);
    when(provider.getIfAvailable()).thenReturn(configService);

    PriceTableProvider tableProvider =
        new PriceTableProvider(properties, provider, registry);
    verify(configService).addListener(any(), any(), captor.capture());

    captor.getValue().receiveConfigInfo(VALID_V2);

    assertThat(tableProvider.current().rateFor("openai", "prompt"))
        .isEqualTo(OptionalDouble.of(0.004));
  }

  @Test
  @DisplayName("非法更新：拒绝生效保持上一版（spec 异常场景：沿用旧表 + 不抛）")
  void invalidUpdateKeepsPrevious() throws Exception {
    when(configService.getConfig(any(), any(), anyLong())).thenReturn(VALID_V1);
    when(provider.getIfAvailable()).thenReturn(configService);

    PriceTableProvider tableProvider =
        new PriceTableProvider(properties, provider, registry);

    tableProvider.applyConfig(INVALID);

    assertThat(tableProvider.current().rateFor("openai", "prompt"))
        .isEqualTo(OptionalDouble.of(0.002));
  }

  @Test
  @DisplayName("无 Nacos 环境：ConfigService 缺席 → 空表降级不抛（单价缺失计数兜底）")
  void noNacosFallsBackToEmptyTable() {
    when(emptyProvider.getIfAvailable()).thenReturn(null);

    PriceTableProvider tableProvider =
        new PriceTableProvider(properties, emptyProvider, registry);

    assertThat(tableProvider.current().size()).isZero();
    assertThat(tableProvider.current().rateFor("openai", "prompt")).isEmpty();
  }
}
