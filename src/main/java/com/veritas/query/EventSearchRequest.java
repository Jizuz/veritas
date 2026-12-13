package com.veritas.query;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import java.util.Map;

/**
 * 事件明细检索请求（spec 输入定义）：
 * 事件域 + 时间窗 + 可选 trace_id 精确反查 + 可选低基数维度过滤 + 分页。
 *
 * <p>紧凑构造校验（40001 指明原因）：from &lt; to、窗口 ≤ 30 天（spec 容量约束）、
 * page ≥ 1、size 1..100（单页上限，tasks 定稿 100）、深分页
 * {@code (page-1)*size + size ≤ 10000}（保护存储层，超限提示收窄时间窗或过滤）。
 *
 * @param domain  事件域（必填，路由索引前缀）
 * @param from    时间窗起点（epoch millis，含）
 * @param to      时间窗终点（epoch millis，含）
 * @param traceId 精确反查（可空：三向关联跳转入口）
 * @param dims    低基数维度过滤（可空 map：tool/error_type/result/provider/kind 等顶层字段）
 * @param page    页码（1 起）
 * @param size    页大小（1..100，默认 20 由 Controller 补）
 */
public record EventSearchRequest(
        EventDomain domain,
        long from,
        long to,
        String traceId,
        Map<String, String> dims,
        int page,
        int size) {

    /** 窗口上限（spec 业务容量约束：事件明细检索 30 天）。 */
    static final long MAX_WINDOW_MS = 30L * 24 * 60 * 60 * 1000;
    /** 单页上限。 */
    static final int MAX_SIZE = 100;
    /** 深分页上限（ES max_result_window 语义，超限拒绝）。 */
    static final int MAX_OFFSET = 10_000;

    public EventSearchRequest {
        if (traceId != null && traceId.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [trace_id] 空白");
        }
        if (from >= to) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 时间窗 from 须早于 to");
        }
        if (to - from > MAX_WINDOW_MS) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 时间窗超上限（≤30 天），请收窄时间窗");
        }
        if (page < 1) {
            throw new BizException(ErrorCode.BAD_PARAM, "参数非法: 字段 [page] 须 ≥ 1");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 字段 [size] 须在 1.." + MAX_SIZE);
        }
        if ((long) (page - 1) * size + size > MAX_OFFSET) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "参数非法: 深分页超限（from+size ≤ " + MAX_OFFSET
                            + "），请收窄时间窗或增加过滤条件");
        }
    }
}
