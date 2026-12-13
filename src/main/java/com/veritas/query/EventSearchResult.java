package com.veritas.query;

import java.util.List;
import java.util.Map;

/**
 * 事件明细检索结果（spec 输出定义）：命中总数 + 事件列表（供控制台分页展示）。
 *
 * <p>items 元素为事件文档 {@code _source} 原样透传（时间戳/trace_id/维度字段/
 * 耗时字段/结果分类按域而异）——新增事件域不改查询契约；索引不存在/无数据 →
 * total=0 + items 空列表（正常空返回，不报错）。
 *
 * @param total 命中总数（trackTotalHits 精确值）
 * @param items 本页事件明细（时间倒序）
 */
public record EventSearchResult(long total, List<Map<String, Object>> items) {
}
