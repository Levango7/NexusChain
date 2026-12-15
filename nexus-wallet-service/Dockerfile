# syntax=docker/dockerfile:1
# NexusChain nexus-wallet-service 多阶段生产 Dockerfile
# ============================================================================
# Phase 2 任务 #102：多阶段构建（Gradle + JDK 17 → distroless java17 nonroot）
#
# 构建上下文必须是 repo 根目录（wallet-service 依赖 project(':nexus-sdk:java')，
# 必须在根构建上下文中构建以解析 project() 引用）：
#   docker build -t nexus-wallet-service:1.9.2 -f nexus-wallet-service/Dockerfile .
#
# Stage 1 (builder): gradle:8.5-jdk17，编译产出 Spring Boot fat jar
# Stage 2 (runtime): gcr.io/distroless/java17-debian13:nonroot (UID=65532, 非 root)
#
# 镜像体积估算：distroless base ~180MB + fat jar ~45-60MB ≈ 225-240MB
#   注：含 SCA/Nacos/Sentinel/Seata/Feign/JPA/Flyway/MySQL/Resilience4j 等依赖，
#   严格 < 200MB 需启用 layered jar 或 jlink 优化（见报告）。
# ============================================================================

# === Stage 1a: deps —— 只按 build 文件解析外部依赖，单独成层 ===
#
# 2026-12-12 根因修复：原实现先 COPY 全部源码再 RUN bootJar，并使用
# `--mount=type=cache,target=/root/.gradle`。GitHub 临时 runner 上 cache mount
# **不跨 job 持久**，于是每次镜像构建都从冷缓存解析钱包模块约 1200 个外部
# artifact（实测 81 分钟仍未下完，撞 90 分钟 job timeout；不是代码失败）。
#
# 现在把「解析外部依赖」放进独立 deps 阶段：只 COPY Gradle wrapper 与各模块的
# build.gradle/settings.gradle/gradle.properties/version.properties，运行
# `:warmWalletExternalDeps`（只解析 ModuleComponentIdentifier，不触发无源码阶段
# 的子模块 jar 构建）。这一层的缓存键只含 build 文件；源码 COPY 在下一阶段，
# 源码改动不会让依赖层失效。BuildKit type=gha 会把这层持久缓存跨 run 复用。
#
# 不再使用 --mount=type=cache：它会在 builder 阶段遮蔽 deps 层里的
# /root/.gradle，使持久层失效（mount 内容又不参与镜像层导出）。
FROM gradle:8.14-jdk17 AS deps
ENV GRADLE_USER_HOME=/root/.gradle
USER root
WORKDIR /workspace

COPY gradlew gradlew.bat build.gradle settings.gradle gradle.properties ./
COPY gradle ./gradle

# 根构建 subprojects 的 build/settings 文件（不 COPY src）
COPY nexus-core/build.gradle ./nexus-core/
COPY nexus-core/settings.gradle ./nexus-core/
COPY nexus-core/nexus-core/build.gradle ./nexus-core/nexus-core/
COPY nexus-core/nexus-core/src/main/resources/version.properties \
     ./nexus-core/nexus-core/src/main/resources/
COPY nexus-sdk/java/build.gradle ./nexus-sdk/java/
COPY nexus-sdk/java/settings.gradle ./nexus-sdk/java/
COPY nexus-common/build.gradle ./nexus-common/
COPY nexus-gateway/build.gradle ./nexus-gateway/
COPY nexus-gateway/settings.gradle ./nexus-gateway/
COPY nexus-bridge/build.gradle ./nexus-bridge/
COPY nexus-bridge/settings.gradle ./nexus-bridge/
COPY nexus-signing-service/build.gradle ./nexus-signing-service/
COPY nexus-signing-service/settings.gradle ./nexus-signing-service/
COPY nexus-wallet-service/build.gradle ./nexus-wallet-service/
COPY nexus-wallet-service/settings.gradle ./nexus-wallet-service/

# includeBuild 的 build/settings 文件
COPY nexus-consortium/settings.gradle ./nexus-consortium/
COPY nexus-consortium/build.gradle ./nexus-consortium/
# consortium/build.gradle applies this ext script at configuration time.
COPY nexus-consortium/config.gradle ./nexus-consortium/
COPY nexus-consortium/common/settings.gradle ./nexus-consortium/common/
COPY nexus-consortium/common/build.gradle ./nexus-consortium/common/
COPY nexus-consortium/crypto/settings.gradle ./nexus-consortium/crypto/
COPY nexus-consortium/crypto/build.gradle ./nexus-consortium/crypto/
COPY nexus-consortium/consortium/build.gradle ./nexus-consortium/consortium/
COPY nexus-settlement/settings.gradle ./nexus-settlement/
COPY nexus-settlement/build.gradle ./nexus-settlement/
COPY nexus-compliance/settings.gradle ./nexus-compliance/
COPY nexus-compliance/build.gradle ./nexus-compliance/
COPY nexus-analytics/settings.gradle ./nexus-analytics/
COPY nexus-analytics/build.gradle ./nexus-analytics/
COPY nexus-oracle/settings.gradle ./nexus-oracle/
COPY nexus-oracle/build.gradle ./nexus-oracle/
COPY nexus-api-gateway/settings.gradle ./nexus-api-gateway/
COPY nexus-api-gateway/build.gradle ./nexus-api-gateway/

RUN ./gradlew :warmWalletExternalDeps --no-daemon

# === Stage 1b: builder —— 继承 deps 层，再 COPY 源码 ===
FROM deps AS builder

# COPY 依赖模块源码（project() 引用 + composite build includeBuild）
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

# COPY 目标模块源码（变更频率高，放最后，最大化分层缓存命中）
COPY nexus-wallet-service ./nexus-wallet-service

# 构建 fat jar：wallet-service bootJar enabled (archiveClassifier='')
# 跳过测试与 jacoco 报告，加速构建。依赖已由 deps 层解析，正常情况下这里
# 只构建 project() 子模块并补少量缺失 artifact。
RUN ./gradlew :nexus-wallet-service:bootJar --no-daemon -x test --info \
    || { echo "[retry] 首次构建失败（疑似 Maven Central 瞬时抖动），30s 后重试一次"; sleep 30; ./gradlew :nexus-wallet-service:bootJar --no-daemon -x test --info; }

# 提取 fat jar（排除 *-plain.jar 普通 jar，wallet-service jar.archiveClassifier='plain'）
RUN find /workspace/nexus-wallet-service/build/libs -name '*.jar' ! -name '*-plain.jar' \
    -exec cp {} /workspace/app.jar \;

# === Stage 1.5: directory builder（2026-09-14 10b 目录预建） ===
# distroless 无 shell/mkdir——prod logback 的 RollingFileAppender 要求
# /var/log/nexus 存在（logback-spring.xml:22），nonroot 无法自建（演练
# CrashLoop 实证类）。.keep 占位使空目录可被 COPY 携带。
FROM busybox:1.36.1 AS dir-builder
RUN mkdir -p /var/log/nexus && \
    touch /var/log/nexus/.keep && \
    chown -R 65532:65532 /var/log/nexus

# === Stage 2: runtime (distroless nonroot) ===
# gcr.io/distroless/java17-debian13:nonroot 默认用户 nonroot (UID=65532)
# 无 shell / 无 curl / 无包管理器，攻击面最小，满足非 root 要求
# 固定 digest（2026-11-06 首钉，取自 master run 42176885852 的 BuildKit 解析；2026-11-12 上游重建 bump：97c47f91…→a854d828…，zlib1g 修复版随入；2026-12-15 上游重建 bump：a854d828…→cbbf1407…→fa16142…，libc-bin CVE-2026-136270 修复版随入（2.41-12+deb13u5→2.41-12+deb13u6），证据见 #866）；构建阶段 gradle 与运行阶段 distroless 必须成对升级，避免 GLIBC 不匹配。
FROM gcr.io/distroless/java17-debian13:nonroot@sha256:fa16142bae7480e63a51927637acfcdc33d4c6fc6357a9db3de13feeec9fc0ac
WORKDIR /app
COPY --from=builder /workspace/app.jar app.jar
# 预建日志目录（属主 nonroot；详见 dir-builder 阶段注释）
COPY --chown=nonroot:nonroot --from=dir-builder /var/log/nexus /var/log/nexus
# busybox 静态二进制（~1.2MB，无动态依赖）：仅用于 compose healthcheck（wget）。
# distroless 无 curl/wget/shell，注入单个静态 busybox 提供 wget 子命令，
# 不引入 shell 与包管理器，保持最小攻击面（DAST 修复 2026-08-28）。
COPY --from=busybox:1.36.1 /bin/busybox /busybox

# 暴露服务端口（与 application.yml server.port: ${SERVER_PORT:8083} 对齐）
EXPOSE 8083

# HEALTHCHECK 说明：distroless nonroot 镜像不含 shell/curl，
# 通过注入的静态 busybox 提供 wget，healthcheck 在编排层配置：
#   - docker-compose: ['CMD', '/busybox', 'wget', '-q', '-O', '/dev/null', 'http://localhost:8083/actuator/health']
#   - Kubernetes: livenessProbe / readinessProbe (httpGet /actuator/health)
# 端点：GET http://localhost:8083/actuator/health

# JVM 参数：
#   -XX:+UseContainerSupport      自动识别容器 cgroup 内存限制
#   -XX:MaxRAMPercentage=75.0     堆上限 = 容器内存 × 75%
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]