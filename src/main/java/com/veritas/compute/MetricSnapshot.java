package com.veritas.compute;

/**
 * series 上次采集快照（任务 9 SnapshotStore 的领域类型，Redis Hash field = ts + value）。
 *
 * @param ts 上次采样时间戳（毫秒）
 * @param value 上次采样值（counter 类为差值基线；gauge 为上一即时值）
 */
public record MetricSnapshot(long ts, double value) {}
