package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.veritas.config.VeritasProperties;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.Map;

import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.apache.rocketmq.spring.core.RocketMQTemplate;

/**
 * StoreConsumer 单元测试（design「消费流程设计」ACK 语义 + 死信）：
 * 正常消息 → pipeline 后 ACK；失败 → 外抛 NACK 重投；重试超限 → 死信转发 +
 * veritas_mq_dlt_total 计数 + 吞掉（防顺序队列无限阻塞）。
 */
@ExtendWith(MockitoExtension.class)
class StoreConsumerTest {

    private static final String DLT_TOPIC = "veritas-metric-dlt";

    @Mock
    private StorePipeline pipeline;

    @Mock
    private RocketMQTemplate template;

    private final ObjectMapper mapper = new ObjectMapper();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final VeritasProperties properties = new VeritasProperties();

    private StoreConsumer consumer;

    @BeforeEach
    void setUp() {
        properties.getMq().setConsumerMaxRetries(3);
        consumer = new StoreConsumer(properties, pipeline, mapper, template, registry);
    }

    private byte[] json(ParsedSample sample) throws JsonProcessingException {
        return mapper.writeValueAsBytes(sample);
    }

    private MessageExt message(byte[] body, int reconsumeTimes) {
        MessageExt ext = new MessageExt();
        ext.setBody(body);
        ext.setReconsumeTimes(reconsumeTimes);
        return ext;
    }

    private ParsedSample sample() {
        return new ParsedSample("app", "inst-1", 1_000L, "http_requests_total",
                Map.of("job", "j"), 150.0, SampleKind.COUNTER, "hash-1");
    }

    @Test
    @DisplayName("正常消息：解析后执行存储序列（ACK——无异常外抛）")
    void validMessageInvokesPipeline() throws Exception {
        consumer.onMessage(message(json(sample()), 0));

        ArgumentCaptor<ParsedSample> captor = ArgumentCaptor.forClass(ParsedSample.class);
        verify(pipeline).process(captor.capture());
        assertThat(captor.getValue().app()).isEqualTo("app");
        assertThat(captor.getValue().metric()).isEqualTo("http_requests_total");
        assertThat(captor.getValue().value()).isEqualTo(150.0);
        assertThat(captor.getValue().ts()).isEqualTo(1_000L);
        assertThat(captor.getValue().labels()).containsEntry("job", "j");
    }

    @Test
    @DisplayName("损坏消息体：外抛触发 NACK 重投")
    void malformedBodyThrowsForNack() {
        assertThatThrownBy(() -> consumer.onMessage(message("not-json".getBytes(), 0)))
                .hasCauseInstanceOf(JsonProcessingException.class);
    }

    @Test
    @DisplayName("处理失败未超限：外抛 NACK（不进死信、不吞）")
    void pipelineFailureBelowLimitThrows() throws Exception {
        doThrow(new IllegalStateException("bulk 队列满")).when(pipeline).process(any());

        assertThatThrownBy(() -> consumer.onMessage(message(json(sample()), 1)))
                .isInstanceOf(IllegalStateException.class);

        verify(template, org.mockito.Mockito.never())
                .syncSend(anyString(), any(Object.class));
    }

    @Test
    @DisplayName("解析失败重试超限：转发死信 + dlt 计数 + 吞掉（不阻塞顺序队列）")
    void malformedBodyExceedingRetriesSendsToDlt() {
        assertThatCode(() -> consumer.onMessage(message("not-json".getBytes(), 3)))
                .doesNotThrowAnyException();

        verify(template).syncSend(eq(DLT_TOPIC), any(Object.class));
        assertThat(registry.counter("veritas_mq_dlt_total").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("处理失败重试超限：转发死信 + dlt 计数 + 吞掉")
    void pipelineFailureExceedingRetriesSendsToDlt() throws Exception {
        doThrow(new IllegalStateException("持久化持续失败")).when(pipeline).process(any());

        assertThatCode(() -> consumer.onMessage(message(json(sample()), 3)))
                .doesNotThrowAnyException();

        verify(template).syncSend(eq(DLT_TOPIC), any(Object.class));
        assertThat(registry.counter("veritas_mq_dlt_total").count()).isEqualTo(1.0);
    }
}
