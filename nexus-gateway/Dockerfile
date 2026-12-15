# syntax=docker/dockerfile:1
# NexusChain nexus-gateway 多阶段生产 Dockerfile
# ============================================================================
# Phase 2 任务 #102：多阶段构建（Gradle + JDK 17 → distroless java17 nonroot）
#
# 构建上下文必须是 repo 根目录（gateway 依赖 project(':nexus-sdk:java')，
# 必须在根构建上下文中构建以解析 project() 引用）：
#   docker build -t nexus-gateway:1.9.7 -f nexus-gateway/Dockerfile .
#
# Stage 1 (builder): gradle:8.5-jdk17，编译产出 Spring Boot fat jar
# Stage 2 (runtime): gcr.io/distroless/java17-debian13:nonroot (UID=65532, 非 root)
#
# 镜像体积估算：distroless base ~180MB + fat jar ~50-70MB ≈ 230-250MB
#   注：含 SCA/Nacos/Sentinel/Seata/Feign/JPA/Redis/Flyway/Web3j 等重依赖，
#   严格 < 200MB 需启用 Spring Boot layered jar 或 jlink 自定义 JRE（见报告）。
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

# 分层缓存优化：先 COPY Gradle wrapper 与根构建配置（变更频率低，命中缓存）
COPY gradlew gradlew.bat build.gradle settings.gradle gradle.properties ./
COPY gradle ./gradle

# COPY 依赖模块源码（project() 引用 + composite build includeBuild）
# nexus-core / nexus-sdk / nexus-rpc-doc：根构建 include 子模块，project() 依赖
COPY nexus-rpc-doc ./nexus-rpc-doc
COPY nexus-core ./nexus-core
COPY nexus-sdk ./nexus-sdk
COPY nexus-common ./nexus-common
# composite build 模块（根 settings.gradle includeBuild）
COPY nexus-consortium ./nexus-consortium
COPY nexus-settlement ./nexus-settlement
COPY nexus-compliance ./nexus-compliance
COPY nexus-analytics ./nexus-analytics
COPY nexus-oracle ./nexus-oracle
COPY nexus-api-gateway ./nexus-api-gateway

# COPY 目标模块源码（变更频率高，放最后，最大化分层缓存命中）
COPY nexus-gateway ./nexus-gateway

# 构建 fat jar：根构建上下文解析 project(':nexus-sdk:java') 依赖
# 跳过测试与 jacoco 报告，加速构建
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :nexus-gateway:bootJar --no-daemon -x test -x jacocoTestReport \
    || { echo "[retry] 首次构建失败（疑似 Maven Central 瞬时抖动），30s 后重试一次"; sleep 30; ./gradlew :nexus-gateway:bootJar --no-daemon -x test -x jacocoTestReport; }

# 提取 fat jar（排除 *-plain.jar 普通 jar）并重命名为 app.jar
RUN find /workspace/nexus-gateway/build/libs -name '*.jar' ! -name '*-plain.jar' \
    -exec cp {} /workspace/app.jar \;

# === Stage 1.5: directory builder（2026-09-14 10b 目录预建） ===
# distroless 无 shell/mkdir——prod logback 的 RollingFileAppender 要求
# /var/log/nexus 存在（logback-spring.xml:23,40），nonroot 无法自建（演练
# CrashLoop 实证类）。.keep 占位使空目录可被 COPY 携带；K8s 挂载会遮盖
# 镜像目录，此处保障无挂载场景（docker run / compose）。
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

# 暴露服务端口（与 application.yml server.port: 8080 对齐）
EXPOSE 8080

# HEALTHCHECK 说明：distroless nonroot 镜像不含 shell/curl，
# 通过注入的静态 busybox 提供 wget，healthcheck 在编排层配置：
#   - docker-compose: ['CMD', '/busybox', 'wget', '-q', '-O', '/dev/null', 'http://localhost:8080/actuator/health']
#   - Kubernetes: livenessProbe / readinessProbe (httpGet /actuator/health)
# 端点：GET http://localhost:8080/actuator/health

# JVM 参数：
#   -XX:+UseContainerSupport      自动识别容器 cgroup 内存限制
#   -XX:MaxRAMPercentage=75.0     堆上限 = 容器内存 × 75%（预留 25% 给非堆/Metaspace/直接内存）
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
