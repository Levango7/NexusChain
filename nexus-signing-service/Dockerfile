# syntax=docker/dockerfile:1
# NexusChain nexus-signing-service 多阶段生产 Dockerfile
# ============================================================================
# Phase 2 任务 #102：多阶段构建（Gradle + JDK 17 → distroless java17 nonroot）
#
# 构建上下文必须是 repo 根目录（signing-service 依赖 project(':nexus-sdk:java')，
# 必须在根构建上下文中构建以解析 project() 引用）：
#   docker build -t nexus-signing-service:1.9.2 -f nexus-signing-service/Dockerfile .
#
# Stage 1 (builder): gradle:8.5-jdk17，编译产出 Spring Boot fat jar
# Stage 2 (runtime): gcr.io/distroless/java17-debian13:nonroot (UID=65532, 非 root)
#
# protobuf 特殊处理：
#   signing-service 应用 com.google.protobuf:0.9.4 插件，从 src/main/proto/*.proto
#   生成 Java gRPC stub 到 build/generated/source/proto/main/{java,grpc}。
#   protoc / protoc-gen-grpc-java 二进制由 protobuf-gradle-plugin 在构建期自动下载，
#   无需在 Dockerfile 中预装。COPY src 已包含 *.proto 源文件，构建时自动生成。
#
# 镜像体积估算：distroless base ~180MB + fat jar ~50-65MB ≈ 230-245MB
#   注：含 gRPC/protobuf/LevelDB/BouncyCastle/SCA 等依赖，
#   严格 < 200MB 需启用 layered jar 或 jlink 优化（见报告）。
# ============================================================================

# === Stage 1a: deps —— 只按 build 文件解析外部依赖，单独成层 ===
#
# 2026-12-13：与 wallet-service 同型修复。原实现先 COPY 全部源码再 RUN bootJar，
# 并用 --mount=type=cache,target=/root/.gradle；GitHub 临时 runner 上 cache mount
# 不跨 job 持久，导致本模块每次冷缓存解析全部外部依赖。master 305c772c 的
# signing 镜像构建实测：配置 16 分钟后 “Building version”，随后 73 分钟无输出，
# 最终 90 分钟 job timeout cancelled（与 wallet 修复前的形态一致）。
#
# deps 阶段只 COPY Gradle wrapper 与各模块 build 文件，运行
# :warmSigningExternalDeps（只解析 ModuleComponentIdentifier，不触发无源码阶段的
# 子模块 jar 构建）。这一层按 build 文件缓存，源码 COPY 在 builder 阶段，
# 源码改动不会让依赖层失效。BuildKit type=gha 会跨 run 复用该层。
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

RUN ./gradlew :warmSigningExternalDeps --no-daemon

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

# COPY 目标模块源码（含 src/main/proto/*.proto，protobuf 插件构建期自动生成 stub）
COPY nexus-signing-service ./nexus-signing-service

# 构建 fat jar：signing-service bootJar enabled (archiveClassifier='')
# protobuf-gradle-plugin 在 bootJar 之前自动执行 generateProto 任务，
# 下载 protoc:3.22.2 + protoc-gen-grpc-java:1.54.0 并生成 Java stub。
# 跳过测试与 jacoco 报告，加速构建。依赖已由 deps 层解析。
RUN ./gradlew :nexus-signing-service:bootJar --no-daemon -x test \
    || { echo "[retry] 首次构建失败（疑似 Maven Central 瞬时抖动），30s 后重试一次"; sleep 30; ./gradlew :nexus-signing-service:bootJar --no-daemon -x test; }

# 提取 fat jar（排除 *-plain.jar 普通 jar，signing-service jar.archiveClassifier='plain'）
RUN find /workspace/nexus-signing-service/build/libs -name '*.jar' ! -name '*-plain.jar' \
    -exec cp {} /workspace/app.jar \;

# === Stage 1.5: directory builder（2026-09-14 10b 目录预建） ===
# /var/log/nexus：prod logback 的 JSON+audit 文件（logback-spring.xml:38,60）
# /app/leveldb：Leveldb.java:40 user.dir/leveldb，@PostConstruct 无条件打开，
# 目录不存在即启动失败（演练 CrashLoop 实证）。
# /app/mpc-keyshares：EncryptedFileKeyShareStore 默认目录（keyshare.dir 默认
# ./mpc-keyshares），KEK 配置后的目录创建 AccessDenied 实证（2026-09-14 演练）。
# /app/mpc-wal：WriteAheadLog 默认目录（wal.dir 默认 ./mpc-wal，
# WriteAheadLog.java:47），构造时目录不可创建即抛 IllegalStateException
# "cannot create WAL dir"（2026-12-25 v6 交付包冷加载实证：缺目录 → 签名服务 CrashLoop）。
# .keep 占位使空目录可被 COPY 携带。
FROM busybox:1.36.1 AS dir-builder
RUN mkdir -p /var/log/nexus /app/leveldb /app/mpc-keyshares /app/mpc-wal && \
    touch /var/log/nexus/.keep /app/leveldb/.keep /app/mpc-keyshares/.keep /app/mpc-wal/.keep && \
    chown -R 65532:65532 /var/log/nexus /app/leveldb /app/mpc-keyshares /app/mpc-wal

# === Stage 2: runtime (distroless nonroot) ===
# gcr.io/distroless/java17-debian13:nonroot 默认用户 nonroot (UID=65532)
# 无 shell / 无 curl / 无包管理器，攻击面最小，满足非 root 要求
# 固定 digest（2026-11-06 首钉，取自 master run 42176885852 的 BuildKit 解析；2026-11-12 上游重建 bump：97c47f91…→a854d828…，zlib1g 修复版随入；2026-12-15 上游重建 bump：a854d828…→cbbf1407…→fa16142…，libc-bin CVE-2026-136270 修复版随入（2.41-12+deb13u5→2.41-12+deb13u6），证据见 #866）；构建阶段 gradle 与运行阶段 distroless 必须成对升级，避免 GLIBC 不匹配。
FROM gcr.io/distroless/java17-debian13:nonroot@sha256:fa16142bae7480e63a51927637acfcdc33d4c6fc6357a9db3de13feeec9fc0ac
WORKDIR /app
COPY --from=builder /workspace/app.jar app.jar
# 预建目录（属主 nonroot；详见 dir-builder 阶段注释）
COPY --chown=nonroot:nonroot --from=dir-builder /var/log/nexus /var/log/nexus
COPY --chown=nonroot:nonroot --from=dir-builder /app/leveldb /app/leveldb
COPY --chown=nonroot:nonroot --from=dir-builder /app/mpc-keyshares /app/mpc-keyshares
COPY --chown=nonroot:nonroot --from=dir-builder /app/mpc-wal /app/mpc-wal
# busybox 静态二进制（~1.2MB，无动态依赖）：仅用于 compose healthcheck（wget）。
# distroless 无 curl/wget/shell，注入单个静态 busybox 提供 wget 子命令，
# 不引入 shell 与包管理器，保持最小攻击面（DAST 修复 2026-08-28）。
COPY --from=busybox:1.36.1 /bin/busybox /busybox

# 暴露服务端口（与 application.yml server.port: ${SERVER_PORT:8082} 对齐）
EXPOSE 8082

# HEALTHCHECK 说明：distroless nonroot 镜像不含 shell/curl，
# 通过注入的静态 busybox 提供 wget，healthcheck 在编排层配置：
#   - docker-compose: ['CMD', '/busybox', 'wget', '-q', '-O', '/dev/null', 'http://localhost:8082/actuator/health']
#   - Kubernetes: livenessProbe / readinessProbe (httpGet /actuator/health)
# 端点：GET http://localhost:8082/actuator/health

# JVM 参数：
#   -XX:+UseContainerSupport      自动识别容器 cgroup 内存限制
#   -XX:MaxRAMPercentage=75.0     堆上限 = 容器内存 × 75%
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]