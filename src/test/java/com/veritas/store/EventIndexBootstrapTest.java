package com.veritas.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.veritas.config.VeritasProperties;
import com.veritas.query.EventDomain;

import java.io.IOException;

import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 事件域索引模板与 ILM 自举单元测试（spec slow-metric-aggregation）：
 * 七域模板/ILM 命名、留存天数（默认对齐 design §8.1：反馈 90 / 评测 180 / 其余 30）、
 * 配置可覆盖、非法留存 fail-fast。
 */
class EventIndexBootstrapTest {

    @SuppressWarnings("unchecked")
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final RestClient restClient = mock(RestClient.class);

    private EventIndexBootstrap bootstrap(VeritasProperties properties) throws IOException {
        when(client.ping()).thenReturn(
                new co.elastic.clients.transport.endpoints.BooleanResponse(true));
        return new EventIndexBootstrap(client, restClient, properties);
    }

    @Test
    @DisplayName("七域模板与 ILM 命名规范")
    void names_follow_convention() {
        assertThat(EventIndexBootstrap.templateName(EventDomain.EVAL)).isEqualTo("mon-eval-template");
        assertThat(EventIndexBootstrap.ilmName(EventDomain.EVAL)).isEqualTo("mon-eval-ilm");
        assertThat(EventIndexBootstrap.templateName(EventDomain.FEEDBACK))
                .isEqualTo("mon-feedback-template");
        assertThat(EventIndexBootstrap.ilmName(EventDomain.FEEDBACK))
                .isEqualTo("mon-feedback-ilm");
    }

    @Test
    @DisplayName("默认留存天数对齐 design §8.1（反馈 90 / 评测 180 / 其余 30）")
    void default_retention_days() throws IOException {
        EventIndexBootstrap bootstrap = bootstrap(new VeritasProperties());
        assertThat(bootstrap.retentionDays(EventDomain.FEEDBACK)).isEqualTo(90);
        assertThat(bootstrap.retentionDays(EventDomain.EVAL)).isEqualTo(180);
        assertThat(bootstrap.retentionDays(EventDomain.REQUEST)).isEqualTo(30);
        assertThat(bootstrap.retentionDays(EventDomain.RAG)).isEqualTo(30);
    }

    @Test
    @DisplayName("留存天数可配置覆盖")
    void retention_days_configurable() throws IOException {
        VeritasProperties properties = new VeritasProperties();
        java.util.Map<String, Integer> days = new java.util.LinkedHashMap<>();
        days.put("feedback", 120);
        days.put("eval", 200);
        properties.getStore().getEvent().setRetentionDays(days);

        EventIndexBootstrap bootstrap = bootstrap(properties);
        assertThat(bootstrap.retentionDays(EventDomain.FEEDBACK)).isEqualTo(120);
        assertThat(bootstrap.retentionDays(EventDomain.EVAL)).isEqualTo(200);
    }

    @Test
    @DisplayName("非法留存天数 fail-fast（启动自检失败）")
    void illegal_retention_fails_fast() throws IOException {
        VeritasProperties properties = new VeritasProperties();
        java.util.Map<String, Integer> days = new java.util.LinkedHashMap<>();
        days.put("feedback", 0);
        properties.getStore().getEvent().setRetentionDays(days);

        EventIndexBootstrap bootstrap = bootstrap(properties);
        assertThatThrownBy(bootstrap::check)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("feedback");
    }
}
