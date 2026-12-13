package com.veritas.mq;

/**
 * 消费组 lag 探测（函数式接口）：返回死信 Topic 之外 delta Topic 的未消费积压量。
 * 抽象为接口便于单测（真实实现见 RocketMQLagProbe——DefaultMQAdminExt 查询）。
 */
@FunctionalInterface
public interface LagProbe {

  /** 当前消费组在 delta Topic 上的总积压（broker max offset - consumer offset）。 */
  long lag() throws Exception;
}
