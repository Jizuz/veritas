package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.veritas.store.EsBulkWriter;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;

/**
 * BackpressureController 单元测试（design「任务 8/11」背压接线）：
 * 队列打满 → suspend 全部 listener 容器（幂等）；水位回落 → resume；未暂停无动作。
 */
@ExtendWith(MockitoExtension.class)
class BackpressureControllerTest {

    @Mock
    private ApplicationContext context;

    @Mock
    private ObjectProvider<EsBulkWriter> writerProvider;

    @Mock
    private EsBulkWriter writer;

    @Mock
    private DefaultRocketMQListenerContainer container;

    @Mock
    private DefaultMQPushConsumer consumer;

    private BackpressureController controller;

    @BeforeEach
    void setUp() {
        lenient().when(context.getBeansOfType(DefaultRocketMQListenerContainer.class))
                .thenReturn(Map.of("storeConsumerContainer", container));
        lenient().when(container.getConsumer()).thenReturn(consumer);
        lenient().when(writerProvider.getIfAvailable()).thenReturn(writer);
        controller = new BackpressureController(context, writerProvider);
    }

    @Test
    @DisplayName("队列打满回调：suspend 全部消费容器（幂等——重复 pause 不重复 suspend）")
    void pauseSuspendsAllContainersIdempotently() {
        controller.pause();
        controller.pause();

        verify(consumer, times(1)).suspend();
    }

    @Test
    @DisplayName("水位回落（< 0.5）：恢复拉取 resume")
    void resumesWhenQueueDrained() {
        when(writer.queueUtilization()).thenReturn(0.2);

        controller.pause();
        controller.checkResume();

        verify(consumer).resume();
    }

    @Test
    @DisplayName("高水位（≥ 0.5）：保持暂停不 resume")
    void staysPausedWhileQueueBusy() {
        when(writer.queueUtilization()).thenReturn(0.95);

        controller.pause();
        controller.checkResume();

        verify(consumer, never()).resume();
    }

    @Test
    @DisplayName("未暂停时定时检查：无 suspend/resume 动作")
    void checkResumeWithoutPauseIsNoop() {
        controller.checkResume();

        verify(consumer, never()).suspend();
        verify(consumer, never()).resume();
    }
}
