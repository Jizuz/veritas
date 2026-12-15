package com.veritas.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * veritas 配置绑定（design「配置管理」——本地基线 + Nacos 动态项 @RefreshScope 热刷新）：
 * 全配置化：目标清单 / 周期 / label 白黑名单 / 单价表 dataId / percentile 映射 /
 * bulk 阈值 / MQ 参数 / token 开关——"改配置不改代码"（灰度即放量开关）。
 */
@RefreshScope
@ConfigurationProperties(prefix = "veritas")
public class VeritasProperties {

    private final Scrape scrape = new Scrape();
    private final Labels labels = new Labels();
    private final Query query = new Query();
    private final Security security = new Security();
    private final Store store = new Store();
    private final Mq mq = new Mq();
    private final Cost cost = new Cost();
    private final Shutdown shutdown = new Shutdown();

    public Scrape getScrape() {
        return scrape;
    }

    public Labels getLabels() {
        return labels;
    }

    public Query getQuery() {
        return query;
    }

    public Security getSecurity() {
        return security;
    }

    public Store getStore() {
        return store;
    }

    public Mq getMq() {
        return mq;
    }

    public Cost getCost() {
        return cost;
    }

    public Shutdown getShutdown() {
        return shutdown;
    }

    /**
     * 抓取调度。
     */
    public static class Scrape {
        private boolean enabled = true;
        private Duration interval = Duration.ofSeconds(30);
        private Duration timeout = Duration.ofSeconds(5);
        private int failureThreshold = 3;
        private int probeInterval = 5;
        private List<String> targets = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public int getProbeInterval() {
            return probeInterval;
        }

        public void setProbeInterval(int probeInterval) {
            this.probeInterval = probeInterval;
        }

        public List<String> getTargets() {
            return targets;
        }

        public void setTargets(List<String> targets) {
            this.targets = targets;
        }
    }

    /**
     * label 白黑名单（高基数防御）。
     */
    public static class Labels {
        private List<String> whitelist = new ArrayList<>(
                List.of("tool", "provider", "model", "intent_kind", "error_type",
                        "kind", "result", "layer", "instance"));
        private List<String> blacklist = new ArrayList<>(
                List.of("uid", "trace_id", "session_id", "mobile"));

        public List<String> getWhitelist() {
            return whitelist;
        }

        public void setWhitelist(List<String> whitelist) {
            this.whitelist = whitelist;
        }

        public List<String> getBlacklist() {
            return blacklist;
        }

        public void setBlacklist(List<String> blacklist) {
            this.blacklist = blacklist;
        }
    }

    /**
     * 查询口径配置。
     */
    public static class Query {

        /**
         * 指标名 → 事件索引/耗时字段（percentile 走事件明细口径的路由表）。
         */
        private Map<String, PercentileMapping> percentileMapping = defaultPercentileMapping();

        /**
         * 查询 API 限流阈值（QPS，design 默认 50，Nacos 可调）。
         */
        private int qpsThreshold = 50;

        /**
         * ES 熔断规则参数（慢调用/异常比例，打开期间查询降级实时层）。
         */
        private final Circuit circuit = new Circuit();

        /**
         * 查询缓存参数（Caffeine 短 TTL，对齐大盘 60s 轮询）。
         */
        private final Cache cache = new Cache();

        /**
         * 系统自适应保护（CPU 默认启用，Load/线程数配置可开）。
         */
        private final SystemGuard systemGuard = new SystemGuard();

        public Map<String, PercentileMapping> getPercentileMapping() {
            return percentileMapping;
        }

        public void setPercentileMapping(Map<String, PercentileMapping> percentileMapping) {
            this.percentileMapping = percentileMapping;
        }

        public int getQpsThreshold() {
            return qpsThreshold;
        }

        public void setQpsThreshold(int qpsThreshold) {
            this.qpsThreshold = qpsThreshold;
        }

        public Circuit getCircuit() {
            return circuit;
        }

        public Cache getCache() {
            return cache;
        }

        public SystemGuard getSystemGuard() {
            return systemGuard;
        }

        private static Map<String, PercentileMapping> defaultPercentileMapping() {
            Map<String, PercentileMapping> mapping = new LinkedHashMap<>();
            mapping.put("gateway_e2e_request_duration_seconds", of("mon-request-*", "duration_ms"));
            mapping.put("gateway_tool_call_duration_seconds", of("mon-tool-*", "duration_ms"));
            mapping.put("yibot_llm_inference_seconds", of("mon-llm-*", "duration_ms"));
            mapping.put("yibot_sse_first_token_seconds", of("mon-llm-*", "first_token_ms"));
            mapping.put("rag_retrieval_duration_seconds", of("mon-rag-*", "duration_ms"));
            return mapping;
        }

        private static PercentileMapping of(String indexPrefix, String durationField) {
            PercentileMapping pm = new PercentileMapping();
            pm.setIndexPrefix(indexPrefix);
            pm.setDurationField(durationField);
            return pm;
        }
    }

    /**
     * ES 熔断参数（design：RT&gt;1s 慢调用或异常比例超阈值 → 打开，半开探测切回）。
     */
    public static class Circuit {
        /**
         * 慢调用判定阈值（RT 超过此值计慢调用）。
         */
        private Duration maxRt = Duration.ofSeconds(1);
        /**
         * 慢调用比例阈值（0..1）。
         */
        private double slowRatio = 0.5;
        /**
         * 异常比例阈值（0..1）。
         */
        private double errorRatio = 0.5;
        /**
         * 熔断判定最小请求数（窗口内不足则不判）。
         */
        private int minRequests = 5;
        /**
         * 统计窗口。
         */
        private Duration statWindow = Duration.ofSeconds(1);
        /**
         * 熔断打开时长（此后半开探测）。
         */
        private Duration timeWindow = Duration.ofSeconds(10);

        public Duration getMaxRt() {
            return maxRt;
        }

        public void setMaxRt(Duration maxRt) {
            this.maxRt = maxRt;
        }

        public double getSlowRatio() {
            return slowRatio;
        }

        public void setSlowRatio(double slowRatio) {
            this.slowRatio = slowRatio;
        }

        public double getErrorRatio() {
            return errorRatio;
        }

        public void setErrorRatio(double errorRatio) {
            this.errorRatio = errorRatio;
        }

        public int getMinRequests() {
            return minRequests;
        }

        public void setMinRequests(int minRequests) {
            this.minRequests = minRequests;
        }

        public Duration getStatWindow() {
            return statWindow;
        }

        public void setStatWindow(Duration statWindow) {
            this.statWindow = statWindow;
        }

        public Duration getTimeWindow() {
            return timeWindow;
        }

        public void setTimeWindow(Duration timeWindow) {
            this.timeWindow = timeWindow;
        }
    }

    /**
     * 查询缓存参数（maximumSize=1000 / 30s 对齐 60s 轮询）。
     */
    public static class Cache {
        private boolean enabled = true;
        private long maximumSize = 1000;
        private Duration expireAfterWrite = Duration.ofSeconds(30);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getMaximumSize() {
            return maximumSize;
        }

        public void setMaximumSize(long maximumSize) {
            this.maximumSize = maximumSize;
        }

        public Duration getExpireAfterWrite() {
            return expireAfterWrite;
        }

        public void setExpireAfterWrite(Duration expireAfterWrite) {
            this.expireAfterWrite = expireAfterWrite;
        }
    }

    /**
     * 系统自适应阈值（负值 = 该项不启用；CPU 跨平台安全默认启用）。
     */
    public static class SystemGuard {
        private double cpu = 0.8;
        private double highestSystemLoad = -1;
        private int maxThread = -1;

        public double getCpu() {
            return cpu;
        }

        public void setCpu(double cpu) {
            this.cpu = cpu;
        }

        public double getHighestSystemLoad() {
            return highestSystemLoad;
        }

        public void setHighestSystemLoad(double highestSystemLoad) {
            this.highestSystemLoad = highestSystemLoad;
        }

        public int getMaxThread() {
            return maxThread;
        }

        public void setMaxThread(int maxThread) {
            this.maxThread = maxThread;
        }
    }

    /**
     * percentile 路由条目。
     */
    public static class PercentileMapping {
        private String indexPrefix;
        private String durationField;

        public String getIndexPrefix() {
            return indexPrefix;
        }

        public void setIndexPrefix(String indexPrefix) {
            this.indexPrefix = indexPrefix;
        }

        public String getDurationField() {
            return durationField;
        }

        public void setDurationField(String durationField) {
            this.durationField = durationField;
        }
    }

    /**
     * 安全面（起步静态 token，形态预留 OIDC）。
     */
    public static class Security {
        private final Token token = new Token();

        public Token getToken() {
            return token;
        }

        /**
         * 静态 Bearer token（默认关——纯内网）。
         */
        public static class Token {
            private boolean enabled = false;
            private String value = "";

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public String getValue() {
                return value;
            }

            public void setValue(String value) {
                this.value = value;
            }
        }
    }

    /**
     * 存储写入参数。
     */
    public static class Store {
        private final Bulk bulk = new Bulk();
        private final Event event = new Event();
        private int queueCapacity = 10_000;

        public Bulk getBulk() {
            return bulk;
        }

        /**
         * 事件域索引参数（模板与 ILM 自举）。
         */
        public Event getEvent() {
            return event;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }

        /**
         * 事件域索引参数：各域留存天数（默认对齐 design §8.1 分层留存）。
         *
         * <p>feedback 90 天 / eval 180 天 / 其余 30 天；上调会挤占共享 ES 容量
         * （design R1），配置非法（≤0）时启动自检失败（fail-fast）。
         */
        public static class Event {
            private java.util.Map<String, Integer> retentionDays = defaultRetentionDays();

            private static java.util.Map<String, Integer> defaultRetentionDays() {
                java.util.Map<String, Integer> map = new java.util.LinkedHashMap<>();
                map.put("request", 30);
                map.put("tool", 30);
                map.put("llm", 30);
                map.put("audit", 30);
                map.put("rag", 30);
                map.put("feedback", 90);
                map.put("eval", 180);
                return map;
            }

            public java.util.Map<String, Integer> getRetentionDays() {
                return retentionDays;
            }

            public void setRetentionDays(java.util.Map<String, Integer> retentionDays) {
                this.retentionDays = retentionDays == null
                        ? defaultRetentionDays() : new java.util.LinkedHashMap<>(retentionDays);
            }

            /**
             * 某域的留存天数（缺省 30 天）。
             */
            public int retentionDays(String domain) {
                Integer days = retentionDays.get(domain);
                return days == null ? 30 : days;
            }
        }

        /**
         * bulk 双阈值 flush。
         */
        public static class Bulk {
            private int maxActions = 1000;
            private Duration flushInterval = Duration.ofSeconds(5);

            public int getMaxActions() {
                return maxActions;
            }

            public void setMaxActions(int maxActions) {
                this.maxActions = maxActions;
            }

            public Duration getFlushInterval() {
                return flushInterval;
            }

            public void setFlushInterval(Duration flushInterval) {
                this.flushInterval = flushInterval;
            }
        }
    }

    /**
     * MQ 管道参数。
     */
    public static class Mq {
        private String topicDelta = "veritas-metric-delta";
        private String topicDlt = "veritas-metric-dlt";
        private String consumerGroup = "veritas-store-writer";
        private int consumerMaxRetries = 16;

        public String getTopicDelta() {
            return topicDelta;
        }

        public void setTopicDelta(String topicDelta) {
            this.topicDelta = topicDelta;
        }

        public String getTopicDlt() {
            return topicDlt;
        }

        public void setTopicDlt(String topicDlt) {
            this.topicDlt = topicDlt;
        }

        public String getConsumerGroup() {
            return consumerGroup;
        }

        public void setConsumerGroup(String consumerGroup) {
            this.consumerGroup = consumerGroup;
        }

        /**
         * 消费重试上限（reconsumeTimes 达上限转死信 Topic；顺序消费需业务自行判定）。
         */
        public int getConsumerMaxRetries() {
            return consumerMaxRetries;
        }

        public void setConsumerMaxRetries(int consumerMaxRetries) {
            this.consumerMaxRetries = consumerMaxRetries;
        }
    }

    /**
     * 费用派生配置。
     */
    public static class Cost {
        private boolean enabled = true;
        private String ratesDataId = "veritas-cost-rates";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getRatesDataId() {
            return ratesDataId;
        }

        public void setRatesDataId(String ratesDataId) {
            this.ratesDataId = ratesDataId;
        }
    }

    /**
     * 优雅停机配置（任务 19，design「优雅停机」）：producer flush / 消费排空 /
     * 资源关闭各阶段超时预算——超时越步（未排空消息留 MQ 重放，不无限阻塞停机）。
     */
    public static class Shutdown {
        private Duration producerFlushTimeout = Duration.ofSeconds(10);
        private Duration consumerDrainTimeout = Duration.ofSeconds(30);
        private Duration closeTimeout = Duration.ofSeconds(10);

        public Duration getProducerFlushTimeout() {
            return producerFlushTimeout;
        }

        public void setProducerFlushTimeout(Duration producerFlushTimeout) {
            this.producerFlushTimeout = producerFlushTimeout;
        }

        public Duration getConsumerDrainTimeout() {
            return consumerDrainTimeout;
        }

        public void setConsumerDrainTimeout(Duration consumerDrainTimeout) {
            this.consumerDrainTimeout = consumerDrainTimeout;
        }

        public Duration getCloseTimeout() {
            return closeTimeout;
        }

        public void setCloseTimeout(Duration closeTimeout) {
            this.closeTimeout = closeTimeout;
        }
    }
}
