package com.veritas.store;

import com.veritas.common.ComponentChecker;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

/**
 * Redis 就绪检查（网络/Disk 层、Caffeine 未命中回退源）：ping 失败拒绝启动。
 */
@Component
@Order(3)
public class RedisBootstrap implements ComponentChecker {

  private static final Logger log = LoggerFactory.getLogger(RedisBootstrap.class);

  private final RedisConnectionFactory connectionFactory;

  public RedisBootstrap(RedisConnectionFactory connectionFactory) {
    this.connectionFactory = connectionFactory;
  }

  @Override
  public String name() {
    return "redis";
  }

  @Override
  public void check() throws IOException {
    RedisConnection connection = connectionFactory.getConnection();
    try {
      String pong = connection.ping();
      if (!"PONG".equalsIgnoreCase(pong)) {
        throw new IOException("Redis ping 异常返回: " + pong);
      }
      log.info("Redis ready, ping OK");
    } finally {
      connection.close();
    }
  }
}
