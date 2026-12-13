#!/usr/bin/env bash
# CI-only helper: build the signing-service boot jar on the host and stage it in
# a path Dockerfile.prebuilt can COPY. Requires setup-java(cache: gradle) in the
# calling workflow; host Gradle cache is why this is minutes instead of the
# >150-minute cold-cache Docker build.
set -euo pipefail
cd "$(dirname "$0")/.."

# 与 CI Build & Test 同口径：仓库在 Windows 上可能检出 CRLF，且脚本不保证执行位。
sed -i 's/\r$//' gradlew
chmod +x gradlew

./gradlew :nexus-signing-service:bootJar --no-daemon -x test

mkdir -p .ci-artifacts/signing
find nexus-signing-service/build/libs -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' \
    -exec cp {} .ci-artifacts/signing/app.jar \;

if [ ! -s .ci-artifacts/signing/app.jar ]; then
    echo "signing boot jar not found under nexus-signing-service/build/libs" >&2
    exit 1
fi

echo "Staged signing boot jar at .ci-artifacts/signing/app.jar"
