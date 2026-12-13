package com.veritas.mq;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.config.VeritasProperties;
import com.veritas.compute.cost.CostDeriver;
import com.veritas.store.EsBulkWriter;
import com.veritas.store.redis.RealtimeWriter;
import com.veritas.store.redis.SnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 存储侧装配（任务 11 接线）：EsBulkWriter Bean（ElasticsearchClient 由 Boot
 * 自动配置提供）+ 背压回调接线（队列打满 → BackpressureController.pause 暂停拉取）。
 * ObjectProvider 双向延迟打破 EsBulkWriter ↔ BackpressureController 循环依赖。
 */
@Configuration
public class StoreConfig {

    @Bean
    public StorePipeline storePipeline(SnapshotStore snapshotStore,
                                       RealtimeWriter realtimeWriter, EsBulkWriter esBulkWriter,
                                       CostDeriver costDeriver) {
        return new StorePipeline(snapshotStore, realtimeWriter, esBulkWriter, costDeriver);
    }

    @Bean(destroyMethod = "close")
    public EsBulkWriter esBulkWriter(VeritasProperties properties,
                                     ObjectProvider<ElasticsearchClient> clientProvider, MeterRegistry registry,
                                     ObjectProvider<BackpressureController> backpressureController) {
        EsBulkWriter writer = new EsBulkWriter(properties, clientProvider.getObject(), registry);
        BackpressureController controller = backpressureController.getIfAvailable();
        if (controller != null) {
            writer.setBackpressureListener(controller::pause);
        }
        return writer;
    }
}
