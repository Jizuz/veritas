# 任务 21（部署工件）：design「容器化镜像（Temurin 17 + 分层 Dockerfile）」
# 多阶段构建：builder（mvn 打包 + 依赖层缓存）→ runtime（JRE + 非 root + Spring layers 分层拷贝）
# 本地构建：docker build -t veritas:0.1.0 .

# ---- 构建层：Maven + Temurin 17（pom 先拷贝缓存依赖层，src 变更不重下依赖）----
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build
COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 mvn -q dependency:go-offline -DskipTests || true
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -q package -DskipTests

# 解包 Spring Boot 分层 jar（layertools：dependencies → loader → application 逐层拷贝提升缓存命中）
FROM eclipse-temurin:17-jre-jammy AS layers
WORKDIR /work
COPY --from=builder /build/target/veritas.jar application.jar
RUN java -Djarmode=layertools -jar application.jar extract

# ---- 运行层：Temurin 17 JRE + 非 root 专用用户 ----
FROM eclipse-temurin:17-jre-jammy
# 非 root 运行（uid/gid 10001 与 K8s runAsNonRoot 对齐）
RUN addgroup --system --gid 10001 veritas \
    && adduser --system --uid 10001 --ingroup veritas --home /app veritas
WORKDIR /app
COPY --from=layers /work/dependencies/ ./
COPY --from=layers /work/spring-boot-loader/ ./
COPY --from=layers /work/snapshot-dependencies/ ./
COPY --from=layers /work/application/ ./
# 日志目录（logback-spring.xml prod 段 FILE appender 落盘点）
RUN mkdir -p /var/log/veritas && chown -R veritas:veritas /var/log/veritas
USER veritas

# 三环境 profile + 依赖地址注入面（application-{dev,test,prod}.yml 全部经环境变量取值）
ENV SPRING_PROFILES_ACTIVE=prod \
    JAVA_OPTS="-Xms512m -Xmx1g" \
    NACOS_ADDR="" \
    NACOS_NAMESPACE="" \
    ES_URIS="" \
    REDIS_HOST="" \
    REDIS_PORT="6379" \
    REDIS_PASSWORD="" \
    ROCKETMQ_NAMESRV=""

EXPOSE 18095
# docker stop 发 SIGTERM → Spring graceful shutdown（design 停机序列：flush→drain→close）
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
