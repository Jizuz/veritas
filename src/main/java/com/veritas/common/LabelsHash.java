package com.veritas.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * label 有序拼接哈希（幂等键成分，采集侧/查询侧共用同一算法防漂移）：
 * sorted(k=v) join '&amp;' 的 SHA-256 hex 截 16。
 *
 * <p>从 MetricParser.labelsHashOf 提出公共（查询 API realtime 直读需以查询方
 * 提供的 label 集重建同一 hash 定位实时层 key）；MetricParser 委托本类单一实现。
 */
public final class LabelsHash {

    private LabelsHash() {
    }

    /**
     * 计算确定性 hash（labels 允许 null/空——空集也产出稳定值）。
     */
    public static String of(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return digest("&");
        }
        StringBuilder canonical = new StringBuilder();
        labels.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> canonical.append(e.getKey()).append('=')
                        .append(e.getValue()).append('&'));
        return digest(canonical.toString());
    }

    private static String digest(String raw) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e); // JVM 标准算法，不可能缺失
        }
    }
}
