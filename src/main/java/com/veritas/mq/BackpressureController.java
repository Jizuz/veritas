package com.veritas.mq;

import com.veritas.store.EsBulkWriter;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 背压控制器（design「任务 8/11」接线）：EsBulkWriter 内存队列打满（offer 被拒）时
 * 暂停消费者拉取（suspend 全部 listener 容器）；定时检查队列水位回落（utilization
 * &lt; 0.5）后恢复拉取（resume）——队列消化与消费限流闭环。
 */
@Component
public class BackpressureController {

    private static final Logger log = LoggerFactory.getLogger(BackpressureController.class);

    /**
     * 恢复拉取的水位阈值（半空）。
     */
    static final double RESUME_THRESHOLD = 0.5;

    private final ApplicationContext applicationContext;
    private final ObjectProvider<EsBulkWriter> writerProvider;
    private volatile boolean paused;

    public BackpressureController(ApplicationContext applicationContext,
                                  ObjectProvider<EsBulkWriter> writerProvider) {
        this.applicationContext = applicationContext;
        this.writerProvider = writerProvider;
    }

    /**
     * 队列打满回调（幂等——已暂停时不重复 suspend）。
     */
    public void pause() {
        if (paused) {
            return;
        }
        paused = true;
        int suspended = 0;
        for (DefaultRocketMQListenerContainer container : listenerContainers()) {
            try {
                container.getConsumer().suspend();
                suspended++;
            } catch (Exception e) {
                log.warn("暂停消费者拉取失败（group={}）：{}", container.getConsumerGroup(),
                        e.getMessage());
            }
        }
        log.warn("ES bulk 队列打满（背压）：已暂停 {} 个消费者容器拉取", suspended);
    }

    /**
     * 定时恢复检查：水位回落后 resume（未暂停时无动作）。
     */
    @Scheduled(fixedDelay = 1000)
    public void checkResume() {
        if (!paused) {
            return;
        }
        EsBulkWriter writer = writerProvider.getIfAvailable();
        if (writer == null || writer.queueUtilization() < RESUME_THRESHOLD) {
            paused = false;
            int resumed = 0;
            for (DefaultRocketMQListenerContainer container : listenerContainers()) {
                try {
                    container.getConsumer().resume();
                    resumed++;
                } catch (Exception e) {
                    log.warn("恢复消费者拉取失败（group={}）：{}", container.getConsumerGroup(),
                            e.getMessage());
                }
            }
            log.info("队列水位回落：已恢复 {} 个消费者容器拉取", resumed);
        }
    }

    private java.util.Collection<DefaultRocketMQListenerContainer> listenerContainers() {
        return applicationContext.getBeansOfType(DefaultRocketMQListenerContainer.class)
                .values();
    }
}
