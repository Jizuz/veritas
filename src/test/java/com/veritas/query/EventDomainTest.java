package com.veritas.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.veritas.common.BizException;
import com.veritas.common.ErrorCode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * EventDomain 单元测试（spec 输入定义：7 事件域 + 索引前缀路由约定）：
 * 域→mon-{domain}-* 映射、parse 大小写不敏感、未知/空白域 40001 指明字段。
 */
class EventDomainTest {

    @Test
    @DisplayName("七域索引前缀映射：mon-{domain}-* 约定")
    void indexPrefixMapping() {
        assertThat(EventDomain.values()).hasSize(7);
        assertThat(EventDomain.REQUEST.indexPattern()).isEqualTo("mon-request-*");
        assertThat(EventDomain.TOOL.indexPattern()).isEqualTo("mon-tool-*");
        assertThat(EventDomain.LLM.indexPattern()).isEqualTo("mon-llm-*");
        assertThat(EventDomain.AUDIT.indexPattern()).isEqualTo("mon-audit-*");
        assertThat(EventDomain.FEEDBACK.indexPattern()).isEqualTo("mon-feedback-*");
        assertThat(EventDomain.RAG.indexPattern()).isEqualTo("mon-rag-*");
        assertThat(EventDomain.EVAL.indexPattern()).isEqualTo("mon-eval-*");
    }

    @Test
    @DisplayName("apiName：全小写域名字符串")
    void apiName() {
        assertThat(EventDomain.REQUEST.apiName()).isEqualTo("request");
        assertThat(EventDomain.FEEDBACK.apiName()).isEqualTo("feedback");
    }

    @Test
    @DisplayName("parse 大小写不敏感：Tool/LLM 均可命中")
    void parseCaseInsensitive() {
        assertThat(EventDomain.parse("tool")).isEqualTo(EventDomain.TOOL);
        assertThat(EventDomain.parse("Tool")).isEqualTo(EventDomain.TOOL);
        assertThat(EventDomain.parse("LLM")).isEqualTo(EventDomain.LLM);
    }

    @Test
    @DisplayName("parse null/空白/未知域：40001 且 msg 指明 domain")
    void parseInvalidRejected() {
        for (String raw : new String[] {null, " ", "http", "mon-request"}) {
            assertThatThrownBy(() -> EventDomain.parse(raw))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("domain")
                    .extracting(e -> ((BizException) e).getCode()).isEqualTo(40001);
        }
    }
}
