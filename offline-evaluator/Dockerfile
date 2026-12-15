# offline-evaluator 镜像（veritas 仓内的**独立运行时**——同仓不同进程）
# 与 veritas 镜像分开构建/发布：评测器是日级批任务，发布节奏与监控服务端不同。
# 本地构建：docker build -t offline-evaluator:0.1.0 .

# ---- 构建层：装依赖到独立前缀（运行层只拷 /install）----
FROM python:3.12-slim AS builder
WORKDIR /build
ENV PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_NO_CACHE_DIR=1
COPY requirements.txt ./
RUN pip install --prefix=/install -r requirements.txt
COPY . .
RUN pip install --prefix=/install .

# ---- 运行层：python slim + 非 root 专用用户（uid 10001 与 K8s runAsNonRoot 对齐）----
FROM python:3.12-slim
RUN addgroup --system --gid 10001 eval \
    && adduser --system --uid 10001 --ingroup eval --home /app eval
WORKDIR /app
COPY --from=builder /install /usr/local
COPY --from=builder /build /app
USER eval

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    EVAL_PORT=18096

EXPOSE 18096
# SIGTERM → uvicorn 优雅停机（停调度 → 释放跑批锁 → 退出）
ENTRYPOINT ["sh", "-c", "exec uvicorn api.main:app --host 0.0.0.0 --port ${EVAL_PORT:-18096}"]
