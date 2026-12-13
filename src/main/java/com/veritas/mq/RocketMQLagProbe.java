package com.veritas.mq;

import org.apache.rocketmq.remoting.protocol.admin.ConsumeStats;
import org.apache.rocketmq.remoting.protocol.admin.OffsetWrapper;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

/**
 * RocketMQ 真实 lag 探测（design「MQ lag 观测」）：DefaultMQAdminExt 单例查询
 * 消费组 ConsumeStats，聚合 offset 差值 = lag。
 */
@Component
@ConditionalOnProperty("rocketmq.name-server")
public class RocketMQLagProbe implements LagProbe {

    private static final Logger log = LoggerFactory.getLogger(RocketMQLagProbe.class);

    private final DefaultMQAdminExt admin;
    private final String consumerGroup;

    public RocketMQLagProbe(
            @Value("${rocketmq.name-server}") String nameServer,
            @Value("${veritas.mq.consumer-group:veritas-store-writer}") String consumerGroup)
            throws Exception {
        this.consumerGroup = consumerGroup;
        this.admin = new DefaultMQAdminExt();
        this.admin.setNamesrvAddr(nameServer);
        this.admin.start();
        log.info("MQ lag 探测器就绪（group={}, namesrv={}）", consumerGroup, nameServer);
    }

    @Override
    public long lag() throws Exception {
        ConsumeStats stats = admin.examineConsumeStats(consumerGroup);
        long total = 0;
        for (OffsetWrapper wrapper : stats.getOffsetTable().values()) {
            total += Math.max(0, wrapper.getBrokerOffset() - wrapper.getConsumerOffset());
        }
        return total;
    }

    @PreDestroy
    public void close() {
        admin.shutdown();
    }
}
