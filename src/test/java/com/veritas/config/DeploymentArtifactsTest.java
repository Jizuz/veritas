package com.veritas.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * 任务 21（部署工件）契约测试：logback-spring.xml / Dockerfile / K8s manifest / README。
 * 固化 design「生产加固」的部署契约防漂移：JSON 日志 + 按天滚动 30 天 + ERROR 独立 appender；
 * 镜像多阶段 + Temurin 17 + 非 root；maxUnavailable=0 + 分离探针 + 反亲和 + 资源配额。
 */
@DisplayName("部署工件契约（任务 21）")
class DeploymentArtifactsTest {

  static final Path PROJECT_ROOT =
      Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();

  static Path path(String relative) {
    return PROJECT_ROOT.resolve(relative).normalize();
  }

  static String read(String relative) throws Exception {
    Path p = path(relative);
    assertThat(p).as("工件应存在：%s", relative).exists();
    return Files.readString(p, StandardCharsets.UTF_8);
  }

  static List<Element> elements(NodeList list) {
    List<Element> out = new ArrayList<>();
    for (int i = 0; i < list.getLength(); i++) {
      out.add((Element) list.item(i));
    }
    return out;
  }

  static Element profile(Document doc, String name) {
    for (Element p : elements(doc.getDocumentElement().getElementsByTagName("springProfile"))) {
      for (String n : p.getAttribute("name").split(",")) {
        if (n.trim().equals(name)) {
          return p;
        }
      }
    }
    return null;
  }

  static String logPatternValue(Document doc) {
    for (Element p : elements(doc.getDocumentElement().getElementsByTagName("property"))) {
      if ("LOG_PATTERN".equals(p.getAttribute("name"))) {
        return p.getAttribute("value");
      }
    }
    return "";
  }

  @Nested
  @DisplayName("logback-spring.xml 生产化日志契约")
  class Logback {

    static Document doc;

    @BeforeAll
    static void parse() throws Exception {
      doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
          .parse(path("src/main/resources/logback-spring.xml").toFile());
    }

    Element prod() {
      Element p = profile(doc, "prod");
      assertThat(p).as("应存在 springProfile name 含 prod").isNotNull();
      return p;
    }

    List<String> appenderNames(Element scope) {
      return elements(scope.getElementsByTagName("appender")).stream()
          .map(e -> e.getAttribute("name")).toList();
    }

    Element appenderElement(Element scope, String name) {
      for (Element e : elements(scope.getElementsByTagName("appender"))) {
        if (e.getAttribute("name").equals(name)) {
          return e;
        }
      }
      return null;
    }

    String childText(Element parent, String childTag) {
      NodeList list = parent.getElementsByTagName(childTag);
      return list.getLength() == 0 ? "" : list.item(0).getTextContent().trim();
    }

    @Test
    @DisplayName("prod 段含 JSON 控制台 + 滚动文件 + ERROR 独立三个 appender")
    void prodProfileThreeAppenders() {
      List<String> names = appenderNames(prod());
      assertThat(names).anyMatch(n -> n.contains("CONSOLE"));
      assertThat(names).anyMatch(n -> n.contains("FILE"));
      assertThat(names).anyMatch(n -> n.contains("ERROR"))
          .as("ERROR 应有独立 appender（对接既有日志订阅）");
    }

    @Test
    @DisplayName("prod 段全部 encoder 走 LogstashEncoder（JSON，MDC trace_id 自动带出）")
    void jsonEncoderEverywhere() {
      Element prod = prod();
      List<Element> encs = elements(prod.getElementsByTagName("encoder"));
      assertThat(encs).isNotEmpty();
      assertThat(encs)
          .allMatch(e -> e.getAttribute("class").contains("LogstashEncoder"))
          .as("prod 段所有 appender 均应为 LogstashEncoder（结构化 JSON）");
    }

    @Test
    @DisplayName("文件 appender 按天滚动保留 30 天")
    void dailyRollingKeep30Days() {
      Element prod = prod();
      NodeList histories = prod.getElementsByTagName("maxHistory");
      assertThat(histories.getLength()).isPositive();
      for (int i = 0; i < histories.getLength(); i++) {
        assertThat(histories.item(i).getTextContent().trim())
            .as("maxHistory 应为 30 天").isEqualTo("30");
      }
      assertThat(prod.getElementsByTagName("timeBasedFileNamingAndTriggeringPolicy").getLength())
          .isPositive().as("应启用按天 + 按大小滚动触发策略");
    }

    @Test
    @DisplayName("ERROR appender 只收 ERROR 级别（LevelFilter ACCEPT/DENY）")
    void errorAppenderLevelFilter() {
      Element prod = prod();
      String errAppender = appenderNames(prod).stream()
          .filter(n -> n.contains("ERROR")).findFirst().orElse(null);
      assertThat(errAppender).isNotNull();
      Element errEl = appenderElement(prod, errAppender);
      Element filter = null;
      for (Element f : elements(errEl.getElementsByTagName("filter"))) {
        if (f.getAttribute("class").equals("ch.qos.logback.core.filter.LevelFilter")) {
          filter = f;
        }
      }
      assertThat(filter).as("ERROR appender 应带 LevelFilter").isNotNull();
      assertThat(childText(filter, "level")).isEqualTo("ERROR");
      assertThat(childText(filter, "onMatch")).isEqualTo("ACCEPT");
      assertThat(childText(filter, "onMismatch")).isEqualTo("DENY");
    }

    @Test
    @DisplayName("非 prod 环境保留人读 pattern 控制台（开发/测试可读性）")
    void devPatternConsole() {
      Element nonProd = profile(doc, "default");
      if (nonProd == null) {
        nonProd = profile(doc, "dev");
      }
      if (nonProd == null) {
        nonProd = doc.getDocumentElement();
      }
      List<Element> encs = elements(nonProd.getElementsByTagName("encoder"));
      assertThat(encs).isNotEmpty();
      assertThat(encs).allMatch(e -> e.getAttribute("class").contains("PatternLayoutEncoder"))
          .as("default/dev 段应保留 pattern 控制台输出");
      String pattern = nonProd.getElementsByTagName("pattern").item(0).getTextContent();
      assertThat(pattern)
          .isEqualTo("${LOG_PATTERN}")
          .as("appender 应统一引用 LOG_PATTERN 属性，避免 pattern 散落多处");
      // 实际 pattern 文本在 property 定义里，断言其不抑制异常堆栈
      String logPatternValue = logPatternValue(doc);
      assertThat(logPatternValue)
          .doesNotContain("nopex")
          .as("人读 pattern 不得抑制异常堆栈（%nopex 会吞掉所有 ERROR 堆栈）");
      assertThat(logPatternValue)
          .contains("%ex")
          .as("人读 pattern 应显式输出异常堆栈");
    }
  }

  @Nested
  @DisplayName("Dockerfile 镜像契约（分层 + Temurin 17 + 非 root）")
  class Docker {

    String dockerfile() throws Exception {
      return read("Dockerfile");
    }

    @Test
    @DisplayName("多阶段构建：maven builder 阶段 + temurin 17 运行层")
    void multiStageTemurin17() throws Exception {
      String d = dockerfile();
      assertThat(d).contains("AS builder");
      assertThat(d).containsPattern("(?i)FROM\\s+maven[:\\d.a-z-]+\\s+AS\\s+builder");
      assertThat(d).containsPattern("(?i)FROM\\s+eclipse-temurin:17-jre");
    }

    @Test
    @DisplayName("分层拷贝（Spring Boot layers：dependencies → loader → application）")
    void layeredCopy() throws Exception {
      String d = dockerfile();
      assertThat(d).contains("layertools");
      assertThat(d.indexOf("/work/dependencies/"))
          .isLessThan(d.indexOf("/work/spring-boot-loader/"));
      assertThat(d.indexOf("/work/spring-boot-loader/"))
          .isLessThan(d.indexOf("/work/application/"));
    }

    @Test
    @DisplayName("非 root 用户运行 + 环境变量注入面（三环境 profile + 依赖地址）")
    void nonRootUserAndEnv() throws Exception {
      String d = dockerfile();
      assertThat(d).containsPattern("(?m)^USER\\s+\\S+");
      assertThat(d).contains("adduser").as("应创建专用运行用户");
      assertThat(d).contains("SPRING_PROFILES_ACTIVE");
      for (String env : new String[] {"NACOS_ADDR", "ES_URIS", "REDIS_HOST", "ROCKETMQ_NAMESRV"}) {
        assertThat(d).contains(env);
      }
    }
  }

  @Nested
  @DisplayName("K8s Deployment 契约（滚动零中断 + 探针 + 反亲和 + 配额）")
  class K8s {

    String deployment() throws Exception {
      return read("deploy/k8s/deployment.yaml");
    }

    @Test
    @DisplayName("滚动发布：maxUnavailable=0 + maxSurge>=1（优雅停机零中断）")
    void rollingZeroDowntime() throws Exception {
      String d = deployment();
      assertThat(d).contains("maxUnavailable: 0");
      assertThat(d).containsPattern("maxSurge:\\s*[1-9]");
      assertThat(d).contains("terminationGracePeriodSeconds: 6")
          .as("停机宽限须覆盖 flush(10s)+drain(30s)+close(10s) 预算");
    }

    @Test
    @DisplayName("分离探针：readiness/liveness 指向 actuator 分离端点 + 启动探针")
    void separatedProbes() throws Exception {
      String d = deployment();
      assertThat(d).contains("/actuator/health/readiness");
      assertThat(d).contains("/actuator/health/liveness");
      assertThat(d).contains("startupProbe").as("启动 fail-fast 自检较慢，需 startupProbe 容忍");
    }

    @Test
    @DisplayName("多实例跨节点反亲和（分片高可用：实例打散）")
    void podAntiAffinity() throws Exception {
      assertThat(deployment()).contains("podAntiAffinity");
      assertThat(deployment()).contains("kubernetes.io/hostname");
    }

    @Test
    @DisplayName("requests/limits 资源配额（JVM -Xmx 与 limits 匹配）")
    void resourcesRequestsLimits() throws Exception {
      String d = deployment();
      assertThat(d).contains("requests:");
      assertThat(d).contains("limits:");
      assertThat(d).contains("memory: \"1Gi\"").as("limits.memory 应与镜像 -Xmx1g 匹配");
    }
  }

  @Nested
  @DisplayName("README 上线导航契约")
  class Readme {

    String readme() throws Exception {
      return read("README.md");
    }

    @Test
    @DisplayName("本地开发：Testcontainers 全套 + e2e 专项命令")
    void localDevCommands() throws Exception {
      String r = readme();
      assertThat(r).contains("Testcontainers");
      assertThat(r).contains("-Dsurefire.excludedGroups=none");
      assertThat(r).contains("E2eVerificationTest");
    }

    @Test
    @DisplayName("三环境 profile + 依赖地址环境变量表 + Topic 预建")
    void profilesEnvAndTopics() throws Exception {
      String r = readme();
      assertThat(r).contains("dev").contains("test").contains("prod");
      assertThat(r).contains("veritas-metric-delta");
      assertThat(r).contains("veritas-metric-dlt");
    }

    @Test
    @DisplayName("上线 checklist 映射 design 上线步骤 + K8s 部署入口")
    void rolloutChecklist() throws Exception {
      String r = readme();
      assertThat(r).contains("deploy/k8s");
      assertThat(r).containsPattern("(?i)checklist|上线");
      assertThat(r).contains("docker build");
    }
  }
}
