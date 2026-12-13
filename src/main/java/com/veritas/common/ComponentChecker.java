package com.veritas.common;

/**
 * 启动自检组件契约：check() 失败即终止启动（fail-fast，design「生产级加固设计」）。
 * 实现方按 @Order 决定自检顺序（Nacos → ES → Redis → RocketMQ）。
 */
public interface ComponentChecker {

  /** 组件名（用于失败信息定位）。 */
  String name();

  /** 连通性/就绪检查，失败抛异常。 */
  void check() throws Exception;
}
