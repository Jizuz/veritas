# veritas 待办事项（延后挂账）

> 环境依赖项，代码已就绪——条件满足后按下述步骤执行。

## 1. 任务 20 e2e 补绿（add-metrics-server 唯一未勾任务）

- **前置**：清理 docker VM 内存（停用不用的容器/镜像，e2e Testcontainers 全家桶需要较大内存）。
- **复跑**（在 veritas 仓库根目录）：

  ```bash
  mvn test -Dtest=E2eVerificationTest -Dsurefire.excludedGroups=none -DargLine=-Xmx1024m
  ```

- **绿后**：勾选 `openspec/changes/archive/2026-12-13-add-metrics-server/tasks.md` 的任务 20（含验收记录摘要）。
- **背景**：非代码问题——用例在内存受限的 docker VM 上 OOM/超时；默认 `mvn test` 已排除 `e2e` tag，不影响 CI 主流程。

## 2. docker build 镜像冒烟（任务 21 自测要点①的镜像形态）

- **前置**：本地代理恢复（`http.docker.internal:3128` 宕 → Docker Hub 不可达，基础镜像拉取失败）。
- **步骤**：

  ```bash
  docker build -t veritas:smoke .
  docker run --rm -p 18095:18095 --env ES_URIS=... --env REDIS_HOST=... \
    --env ROCKETMQ_NAMESRV=... veritas:smoke --spring.profiles.active=dev
  ```

  期望：容器起服务自检四组件全绿（nacos/ES/redis/rocketmq OK）+ `docker stop` 停机六步骤序列。
- **背景**：当前已用宿主直跑 jar + SIGTERM 完成**等价验证**（探活/停机序列全绿，见
  `openspec/changes/archive/2026-12-13-add-metrics-server/tasks.md` 任务 21 记录）——
  镜像冒烟仅为补齐 Docker 运行时形态（layertools 分层与 Dockerfile 契约已由测试覆盖）。
