package com.veritas.observe;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;
import com.veritas.store.RedisBootstrap;

/**
 * 探针分离集成测试（任务 18 红阶段，自测要点③关键场景）：
 * 停 ES → readiness NOT_READY（503）且 liveness 仍 UP（200）——
 * 依赖故障摘流量（readiness）不杀容器（liveness 只看进程存活态）。
 *
 * <p>Redis 探针经 @MockBean RedisBootstrap 置 UP（test profile 无 Redis）；
 * Nacos/MQ 在 test profile 不装配（indicator 条件注册）。
 */
@SpringBootTest(properties = {
        "spring.profiles.active=test",
        "veritas.scrape.enabled=false"
})
@AutoConfigureMockMvc
class ReadinessProbeEsTest {

    private static final DockerImageName ES_IMAGE =
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:8.13.4");

    private static final boolean DOCKER =
            DockerClientFactory.instance().isDockerAvailable();

    private static final ElasticsearchContainer ES = DOCKER ? startEs() : null;

    private static ElasticsearchContainer startEs() {
        ElasticsearchContainer container = new ElasticsearchContainer(ES_IMAGE)
                .withEnv("xpack.security.enabled", "false")
                .withEnv("ES_JAVA_OPTS", "-Xms256m -Xmx512m")
                .withCreateContainerCmdModifier(cmd -> cmd.withMemory(900L * 1024 * 1024));
        container.setWaitStrategy(Wait.forHttp("/").forPort(9200).forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(2)));
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void esProperties(DynamicPropertyRegistry registry) {
        if (DOCKER) {
            registry.add("spring.elasticsearch.uris", () -> "http://" + ES.getHttpHostAddress());
        }
    }

    @MockBean
    RedisBootstrap redisBootstrap;

    @Autowired
    MockMvc mockMvc;

    @Test
    @DisplayName("停 ES → readiness 503 摘流量，liveness 仍 200（进程健康）")
    void readinessReflectsEsWhileLivenessStaysUp() throws Exception {
        assumeTrue(DOCKER, "Docker 不可用，跳过探针分离集成测试");

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        ES.stop();

        assertAll(
                () -> mockMvc.perform(get("/actuator/health/readiness"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.status").value(org.hamcrest.Matchers.anyOf(
                                org.hamcrest.Matchers.is("DOWN"),
                                org.hamcrest.Matchers.is("OUT_OF_SERVICE")))),
                () -> mockMvc.perform(get("/actuator/health/liveness"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("UP")));
    }
}
