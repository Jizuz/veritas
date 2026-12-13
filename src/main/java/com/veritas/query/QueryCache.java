package com.veritas.query;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 查询结果缓存（design：Caffeine maximumSize=1000 / expireAfterWrite=30s，
 * 对齐大盘 60s 轮询的重复窗口直命中）：
 * 仅缓存非 realtime 结果；降级结果（degraded=true）不落缓存由调用方判定
 * （缓存层只管存取与命中率，语义过滤在服务层）。
 *
 * <p>命中/未命中计数（AtomicLong）为任务 18 自举指标预留数据源。
 * disabled 形态（enabled=false）put 无效、getIfPresent 恒 null——测试与
 * 关闭场景直通。
 */
public final class QueryCache {

    private final Cache<QueryCacheKey, Object> store;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

    private QueryCache(Cache<QueryCacheKey, Object> store) {
        this.store = store;
    }

    /**
     * 关闭形态（put/get 皆空转，不计数）。
     */
    public static QueryCache disabled() {
        return new QueryCache(null);
    }

    /**
     * 构建缓存（参数来自 veritas.query.cache 配置）。
     */
    public QueryCache(long maximumSize, Duration expireAfterWrite) {
        this(Caffeine.newBuilder()
                .maximumSize(maximumSize)
                .expireAfterWrite(expireAfterWrite)
                .build());
    }

    /**
     * 取缓存（miss 计数 +1，返回 null；disabled 恒 null 不计数）。
     */
    @SuppressWarnings("unchecked")
    public <T> T getIfPresent(QueryCacheKey key) {
        if (store == null) {
            return null;
        }
        Object value = store.getIfPresent(key);
        if (value == null) {
            misses.incrementAndGet();
            return null;
        }
        hits.incrementAndGet();
        return (T) value;
    }

    /**
     * 写缓存（disabled 空转）。
     */
    public void put(QueryCacheKey key, Object value) {
        if (store != null) {
            store.put(key, value);
        }
    }

    /**
     * 命中次数（任务 18 缓存命中率指标数据源）。
     */
    public long hitCount() {
        return hits.get();
    }

    /**
     * 未命中次数。
     */
    public long missCount() {
        return misses.get();
    }
}
