package com.veritas.mq;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.veritas.compute.MetricSnapshot;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import com.veritas.store.redis.SnapshotStore;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * StorePipeline 单元测试（design「消费流程设计」）：读快照 → 差值 → bulk ES →
 * 实时层（失败不阻断）→ 推进快照；ES 入队被拒 → 外抛（NACK 重投）且快照不推进。
 */
@ExtendWith(MockitoExtension.class)
class StorePipelineTest {

    @Mock
    private SnapshotStore snapshotStore;

    @Mock
    private RealtimeWriter realtimeWriter;

    @Mock
    private EsBulkWriter esBulkWriter;

    private StorePipeline pipeline;

    @BeforeEach
    void setUp() {
        pipeline = new StorePipeline(snapshotStore, realtimeWriter, esBulkWriter, null);
    }

    private ParsedSample counterSample(long ts, double value) {
        return new ParsedSample("app", "inst-1", ts, "http_requests_total",
                Map.of("job", "j"), value, SampleKind.COUNTER, "hash-1");
    }

    @Test
    @DisplayName("首采（无快照）：不写 ES、建快照基线、刷新实时层")
    void firstSampleEstablishesSnapshotWithoutEsDocument() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(null);

        pipeline.process(counterSample(1_000L, 100.0));

        verify(esBulkWriter, never()).offer(any(), anyDouble());
        verify(snapshotStore).advance(eq("app"), eq("inst-1"), eq("http_requests_total"),
                eq("hash-1"), eq(new MetricSnapshot(1_000L, 100.0)));
        verify(realtimeWriter).refresh("app", "http_requests_total", "hash-1", 100.0);
    }

    @Test
    @DisplayName("counter 增量：写 ES 增量文档（delta 值）+ 快照推进到新采样")
    void counterDeltaWritesEsDocumentAndAdvancesSnapshot() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);

        pipeline.process(counterSample(1_000L, 150.0));

        verify(esBulkWriter).offer(any(), eq(50.0));
        verify(snapshotStore).advance(eq("app"), eq("inst-1"), eq("http_requests_total"),
                eq("hash-1"), eq(new MetricSnapshot(1_000L, 150.0)));
        verify(realtimeWriter).refresh("app", "http_requests_total", "hash-1", 150.0);
    }

    @Test
    @DisplayName("实时层刷新失败仅 WARN：不阻断 ACK，快照照常推进")
    void realtimeFailureDoesNotBlockAdvance() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);
        doThrow(new IllegalStateException("redis 抖动")).when(realtimeWriter)
                .refresh(anyString(), anyString(), anyString(), anyDouble());

        assertThatCode(() -> pipeline.process(counterSample(1_000L, 150.0)))
                .doesNotThrowAnyException();

        verify(snapshotStore).advance(eq("app"), eq("inst-1"), eq("http_requests_total"),
                eq("hash-1"), eq(new MetricSnapshot(1_000L, 150.0)));
    }

    @Test
    @DisplayName("ES 入队被拒（队列满）：外抛触发 NACK 且快照不推进（重投后重算差值）")
    void rejectedEsOfferThrowsWithoutAdvance() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(false);

        assertThatThrownBy(() -> pipeline.process(counterSample(1_000L, 150.0)))
                .isInstanceOf(IllegalStateException.class);

        verify(snapshotStore, never()).advance(anyString(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    @DisplayName("乱序/重复（ts 不单调递增）：不写 ES、不推进快照、不回退实时层")
    void staleOrDuplicateSampleIsDroppedEntirely() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(1_030L, 150.0));

        pipeline.process(counterSample(1_000L, 120.0));

        verify(esBulkWriter, never()).offer(any(), anyDouble());
        verify(snapshotStore, never()).advance(anyString(), anyString(), anyString(),
                anyString(), any());
        verify(realtimeWriter, never()).refresh(anyString(), anyString(), anyString(),
                anyDouble());
    }

    @Test
    @DisplayName("fallback 直写：入队被拒不外抛（由生产者计数观测）")
    void writeDirectSwallowsFailureForProducerFallback() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(false);

        assertThatCode(() -> pipeline.writeDirect(counterSample(1_000L, 150.0)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("fallback 直写成功路径：与消费序列同款差值/双写/推进")
    void writeDirectExecutesSamePipeline() {
        when(snapshotStore.read(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MetricSnapshot(970L, 100.0));
        when(esBulkWriter.offer(any(), anyDouble())).thenReturn(true);

        pipeline.writeDirect(counterSample(1_000L, 150.0));

        verify(esBulkWriter).offer(any(), eq(50.0));
        verify(snapshotStore).advance(eq("app"), eq("inst-1"), eq("http_requests_total"),
                eq("hash-1"), eq(new MetricSnapshot(1_000L, 150.0)));
    }
}

