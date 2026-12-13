package com.veritas.mq;

import com.veritas.common.ComponentChecker;
import java.io.IOException;
import java.util.Set;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * RocketMQ 就绪检查（design MQ 管道设计）：
 * producer 启动状态（namesrv 可达由 rocketmq-spring producer start 天然 fail-fast）
 * + topic 存在性校验（缺失仅 WARN——由预建/自动创建/发送路径兜底，不允许阻断：
 *   Topic 缺失导致的是发送失败→fallback 直写，不丢数据）。
 */
// 条件镜像 RocketMQAutoConfiguration 的 @ConditionalOnProperty（name-server + producer.group）：
// 不用 @ConditionalOnBean(RocketMQTemplate)——starter auto-config 的 REGISTER_BEAN 晚于普通
// scan 类，jar 物理类序反转时（observe 先于 mq 评估）该条件必然失效并炸出装配错序。
@Component
@ConditionalOnProperty(
    prefix = "rocketmq",
    name = {"name-server", "producer.group"})
@Order(4)
public class MqBootstrap implements ComponentChecker {

  private static final Logger log = LoggerFactory.getLogger(MqBootstrap.class);

  private final RocketMQTemplate template;
  private final String topicDelta;
  private final String topicDlt;
  private final String namesrvAddr;

  public MqBootstrap(
      RocketMQTemplate template,
      @Value("${veritas.mq.topic-delta:veritas-metric-delta}") String topicDelta,
      @Value("${veritas.mq.topic-dlt:veritas-metric-dlt}") String topicDlt,
      // namesrv 显式注入：DefaultMQAdminExt 无参构造不会继承 rocketmq.name-server
      // （旧实现 connect to null——selfcheck=true 的 MQ 校验从未真实执行过）
      @Value("${rocketmq.name-server:}") String namesrvAddr) {
    this.template = template;
    this.topicDelta = topicDelta;
    this.topicDlt = topicDlt;
    this.namesrvAddr = namesrvAddr;
  }

  @Override
  public String name() {
    return "rocketmq";
  }

  @Override
  public void check() throws IOException {
    if (template.getProducer() == null) {
      throw new IOException("RocketMQ producer 未启动");
    }
    verifyTopicExists(topicDelta);
    verifyTopicExists(topicDlt);
  }

  private void verifyTopicExists(String topic) throws IOException {
    try {
      org.apache.rocketmq.tools.admin.DefaultMQAdminExt admin =
          new org.apache.rocketmq.tools.admin.DefaultMQAdminExt();
      try {
        admin.setNamesrvAddr(namesrvAddr);
        admin.start();
        Set<String> topics = admin.fetchAllTopicList().getTopicList();
        if (topics.contains(topic)) {
          log.info("RocketMQ topic '{}' exists", topic);
        } else {
          // 不阻断：Topic 预建/自动创建兜底（design 上线步骤），缺失走 fallback 直写
          log.warn(
              "RocketMQ topic '{}' 不存在——依赖预建或 broker autoCreateTopicEnable；"
                  + "发送失败将走 fallback 直写，不丢数据",
              topic);
        }
      } finally {
        admin.shutdown();
      }
    } catch (MQClientException | RemotingException e) {
      throw new IOException("RocketMQ admin 检查失败: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("RocketMQ admin 检查被中断", e);
    }
  }
}
