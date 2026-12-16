#!/usr/bin/env bash
# CI-only helper: build a Java module's boot jar on the host and stage it in a
# path its Dockerfile.prebuilt can COPY. Requires setup-java(cache: gradle) in
# the calling workflow; the host Gradle cache is why this is minutes instead of
# the >150-minute cold-cache Docker Gradle build.
set -euo pipefail
cd "$(dirname "$0")/.."

MODULE="${1:-}"
case "$MODULE" in
  nexus-signing-service)
    GRADLE_TASK=":nexus-signing-service:bootJar"
    ;;
  nexus-gateway)
    GRADLE_TASK=":nexus-gateway:bootJar"
    ;;
  nexus-wallet-service)
    GRADLE_TASK=":nexus-wallet-service:bootJar"
    ;;
  nexus-bridge)
    GRADLE_TASK=":nexus-bridge:bootJar"
    ;;
  *)
    echo "unsupported prebuilt module: $MODULE" >&2
    exit 2
    ;;
esac

# 与 CI Build & Test 同口径：仓库在 Windows 上可能检出 CRLF，且脚本不保证执行位。
sed -i 's/\r$//' gradlew
chmod +x gradlew

./gradlew "$GRADLE_TASK" --no-daemon -x test

DEST=".ci-artifacts/$MODULE"
mkdir -p "$DEST"
find "$MODULE/build/libs" -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' \
    -exec cp {} "$DEST/app.jar" \;

if [ ! -s "$DEST/app.jar" ]; then
    echo "boot jar not found under $MODULE/build/libs" >&2
    exit 1
fi

echo "Staged $MODULE boot jar at $DEST/app.jar"
