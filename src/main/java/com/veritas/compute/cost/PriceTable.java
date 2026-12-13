package com.veritas.compute.cost;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;

/**
 * 单价表（llm-cost-derivation「输入定义」）：provider → kind（prompt/completion）→ 单价。
 *
 * <p>不可变值对象；经 {@link #parse(String)} 从 dataId JSON 构建，构建期完成全部校验
 * （负数 / 非数值 / 未知 kind / 重复键 → 拒绝），非法配置永远到不了生效表。
 */
public final class PriceTable {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static final PriceTable EMPTY = new PriceTable(Map.of());

    private final Map<String, Map<String, Double>> rates;

    private PriceTable(Map<String, Map<String, Double>> rates) {
        this.rates = Map.copyOf(rates);
    }

    /**
     * 空表（无 Nacos / dataId 未配置降级）。
     */
    static PriceTable empty() {
        return EMPTY;
    }

    /**
     * 解析并校验单价表 JSON（{"provider":{"prompt":0.002,"completion":0.008}}）。
     *
     * @throws IllegalArgumentException 配置非法（非对象/非数值/负数/未知 kind/重复键/解析失败）
     */
    public static PriceTable parse(String json) {
        if (json == null || json.isBlank()) {
            return EMPTY;
        }
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("单价表 JSON 解析失败: " + e.getOriginalMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("单价表须为 JSON 对象");
        }
        Map<String, Map<String, Double>> parsed = new LinkedHashMap<>();
        root.fields().forEachRemaining(providerEntry -> {
            String provider = providerEntry.getKey();
            if (provider == null || provider.isBlank()) {
                throw new IllegalArgumentException("单价表 provider 键为空");
            }
            JsonNode kindNode = providerEntry.getValue();
            if (kindNode == null || !kindNode.isObject()) {
                throw new IllegalArgumentException(provider + " 单价须为 prompt/completion 对象");
            }
            Map<String, Double> kinds = new LinkedHashMap<>();
            kindNode.fields().forEachRemaining(kindEntry -> {
                String kind = kindEntry.getKey();
                if (!"prompt".equals(kind) && !"completion".equals(kind)) {
                    throw new IllegalArgumentException("未知 kind 键（仅 prompt/completion）: " + kind);
                }
                JsonNode valueNode = kindEntry.getValue();
                if (valueNode == null || !valueNode.isNumber()) {
                    throw new IllegalArgumentException(provider + "." + kind + " 单价须为数值");
                }
                double rate = valueNode.asDouble();
                if (rate < 0 || !Double.isFinite(rate)) {
                    throw new IllegalArgumentException(provider + "." + kind + " 单价非法: " + rate);
                }
                kinds.put(kind, rate);
            });
            parsed.put(provider, kinds);
        });
        return new PriceTable(parsed);
    }

    /**
     * 查单价：未知 provider / kind → empty（调用方计「单价缺失」）。
     */
    public OptionalDouble rateFor(String provider, String kind) {
        Map<String, Double> kinds = provider == null ? null : rates.get(provider);
        Double rate = kinds == null ? null : kinds.get(kind);
        return rate == null ? OptionalDouble.empty() : OptionalDouble.of(rate);
    }

    /**
     * 生效 provider 数（观测/日志用）。
     */
    public int size() {
        return rates.size();
    }

    Map<String, Map<String, Double>> rates() {
        return new LinkedHashMap<>(rates);
    }
}
