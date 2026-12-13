package com.veritas.compute.cost;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.veritas.config.VeritasProperties;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 单价表提供者（design 选型B：Nacos 动态配置，dataId 独立）：
 * 启动 getConfig 初始加载 + addListener 运行期热刷新（单价变更下一派生周期生效，历史不追溯）；
 * 校验失败拒绝生效保持上一版（spec「异常场景」）；无 Nacos 环境空表降级（单价缺失计数兜底）。
 */
public class PriceTableProvider {

    private static final Logger log = LoggerFactory.getLogger(PriceTableProvider.class);
    private static final String GROUP = "DEFAULT_GROUP";

    private final String dataId;
    private volatile PriceTable table = PriceTable.empty();

    public PriceTableProvider(VeritasProperties properties,
                              ObjectProvider<ConfigService> configServiceProvider, MeterRegistry registry) {
        this.dataId = properties.getCost().getRatesDataId();
        ConfigService service = configServiceProvider.getIfAvailable();
        if (service == null) {
            log.info("Nacos ConfigService 缺席（无 Nacos 环境），单价表空表降级：单价缺失计数兜底");
            return;
        }
        try {
            applyConfig(service.getConfig(dataId, GROUP, 5_000L));
            service.addListener(dataId, GROUP, nacosListener());
            log.info("单价表 Nacos 监听注册：dataId={}，初始生效 provider 数={}", dataId, table.size());
        } catch (NacosException e) {
            log.warn("单价表 Nacos 初始加载/监听失败（保持当前表）：{}", e.getMessage());
        }
    }

    /**
     * 当前生效单价表（volatile 快照读）。
     */
    public PriceTable current() {
        return table;
    }

    /**
     * 应用一段新配置（初始加载与 listener 回调共用）：校验失败保持上一版。
     */
    void applyConfig(String json) {
        try {
            PriceTable next = PriceTable.parse(json);
            this.table = next;
            log.info("单价表生效：{} 个 provider", next.size());
        } catch (IllegalArgumentException e) {
            log.warn("单价表配置非法，拒绝生效保持上一版：{}", e.getMessage());
        }
    }

    /**
     * Nacos dataId（装配/测试观测用）。
     */
    public String dataId() {
        return dataId;
    }

    /**
     * 监听器适配（包级可见便于测试直接驱动回调）。
     */
    Listener nacosListener() {
        return new Listener() {
            @Override
            public void receiveConfigInfo(String configInfo) {
                applyConfig(configInfo);
            }

            @Override
            public Executor getExecutor() {
                return null;
            }
        };
    }
}
