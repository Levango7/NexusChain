# syntax=docker/dockerfile:1
# NexusChain nexus-compliance 库模块 Dockerfile
# ============================================================================
# Phase 2 任务 #102：多阶段构建（Gradle + JDK 17 → distroless java17 nonroot）
#
# ⚠️ 重要：nexus-compliance 是库模块，不是可独立运行的 Spring Boot 服务。
#   - build.gradle 中 bootJar.enabled = false（不产出 fat jar）
#   - 无 @SpringBootApplication / 无 main class / 无 application.yml
#   - 作为 composite build (includeBuild) 被 nexus-gateway 消费
#
# 本 Dockerfile 产出包含 plain jar 的 artifact 镜像，用途：
#   1. 推送到制品库（CI 产出物归档）
#   2. 被其他镜像构建引用（COPY --from=nexus-compliance:1.9.7 /app/app.jar）
#   不作为服务运行（无 ENTRYPOINT / 无 EXPOSE）。
#
# 构建上下文必须是 repo 根目录：
#   docker build -t nexus-compliance:1.9.7 -f nexus-compliance/Dockerfile .
#
# 镜像体积估算：distroless base ~180MB + plain jar ~30-40KB ≈ ~180MB
# ============================================================================

# === Stage 1: builder ===
FROM gradle:8.14-jdk17 AS builder

# 依赖缓存（本项修复）：把 GRADLE_USER_HOME 挂到 BuildKit cache mount。
#
# 修复前的实际行为：`RUN ./gradlew` 这一层每次源码变动就失效，gradle 会重新下载
#   - gradle 发行版（wrapper 解压 ~130MB）
#   - 全部第三方依赖（数百 MB）
# 两者都要访问 Maven Central。瞬时抖动曾直接打红 nexus-gateway 镜像构建
# （CI 已有 3 次重试兜底，但那是缓解不是根治）。
#
# 显式设 GRADLE_USER_HOME 而不依赖 HOME 推断：gradle 镜像默认 User=root 且未设该变量，
# 上游一旦改默认用户，mount 路径会与 gradle 实际使用目录不一致 —— 构建仍成功、
# 缓存却不再命中，属静默失效。显式声明后这个一致性在文件里可见。
ENV GRADLE_USER_HOME=/root/.gradle

USER root
WORKDIR /workspace

# 分层缓存优化：先 COPY Gradle wrapper 与根构建配置
COPY gradlew gradlew.bat build.gradle settings.gradle gradle.properties ./
COPY gradle ./gradle

# COPY 依赖模块源码（composite build includeBuild 链）
COPY nexus-rpc-doc ./nexus-rpc-doc
COPY nexus-core ./nexus-core
COPY nexus-sdk ./nexus-sdk
COPY nexus-common ./nexus-common
COPY nexus-consortium ./nexus-consortium
COPY nexus-settlement ./nexus-settlement
COPY nexus-compliance ./nexus-compliance
COPY nexus-analytics ./nexus-analytics
COPY nexus-oracle ./nexus-oracle
COPY nexus-api-gateway ./nexus-api-gateway

# 构建 plain jar（bootJar disabled，jar.archiveClassifier=''）
# 跳过测试与 jacoco 报告，加速构建
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :nexus-compliance:jar --no-daemon -x test -x jacocoTestReport \
    || { echo "[retry] 首次构建失败（疑似 Maven Central 瞬时抖动），30s 后重试一次"; sleep 30; ./gradlew :nexus-compliance:jar --no-daemon -x test -x jacocoTestReport; }

# 提取 plain jar 并重命名为 app.jar
RUN find /workspace/nexus-compliance/build/libs -name '*.jar' \
    -exec cp {} /workspace/app.jar \;

# === Stage 2: artifact (distroless nonroot, 无 ENTRYPOINT) ===
# gcr.io/distroless/java17-debian13:nonroot 默认用户 nonroot (UID=65532)
# 无 shell / 无 curl / 无包管理器，满足非 root 要求
# 固定 digest（2026-11-06 首钉，取自 master run 42176885852 的 BuildKit 解析；2026-11-12 上游重建 bump：97c47f91…→a854d828…，zlib1g 修复版随入；2026-12-15 上游重建 bump：a854d828…→cbbf1407…→fa16142…，libc-bin CVE-2026-136270 修复版随入（2.41-12+deb13u5→2.41-12+deb13u6），证据见 #866）；构建阶段 gradle 与运行阶段 distroless 必须成对升级，避免 GLIBC 不匹配。
FROM gcr.io/distroless/java17-debian13:nonroot@sha256:fa16142bae7480e63a51927637acfcdc33d4c6fc6357a9db3de13feeec9fc0ac
WORKDIR /app
COPY --from=builder /workspace/app.jar app.jar

# 库模块：无服务端口、无 ENTRYPOINT，作为 jar artifact 容器。
# 如需提取 jar：docker create --name tmp nexus-compliance:1.9.7 && \
#               docker cp tmp:/app/app.jar ./ && docker rm tmp