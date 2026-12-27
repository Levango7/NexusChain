#!/usr/bin/env bash
# ============================================================================
# build-delivery-bundle.sh — 私有化交付包（离线可装）生成器
# ============================================================================
# 目的：把「仓库」变成「客户/交付方能拿走就装」的东西：
#       ① helm chart 包（可离线 install）；
#       ② 机器可读的依赖清单（镜像 + 版本 + 来源路径）；
#       ③ 校验和（SHA256SUMS）；
#       ④ 可选：镜像 tar（--with-images，需要本地已有镜像）。
#
# 设计原则（与 scripts/doctor.sh 一致）：
#   · **缺前置 ≠ 失败**：helm / docker 缺失时对应产物记 SKIP 并写明缺什么；
#   · **不联网**：镜像拉取是交付方/ops 的事，本脚本只打包本地已有的东西；
#   · **不落仓库**：产物默认写 `build/`（已被 .gitignore），可用 --out 改；
#   · **产物可核对**：每个文件都进 SHA256SUMS，manifest.json 记来源与版本。
#
# 用法：
#   bash scripts/build-delivery-bundle.sh                     # chart + 清单 + 校验和
#   bash scripts/build-delivery-bundle.sh --out D:/delivery   # 指定输出目录
#   bash scripts/build-delivery-bundle.sh --with-images       # 额外 docker save 镜像 tar
#   bash scripts/build-delivery-bundle.sh --compose-images    # 只含 compose 路径的基础设施镜像
#   bash scripts/build-delivery-bundle.sh --with-sbom         # 额外生成 CycloneDX SBOM（需 trivy）
#
# SBOM 说明（--with-sbom）：
#   分两层：① 文件系统层（jar / 依赖清单）② 镜像层（images/*.tar 逐镜像）。
#   需要 trivy 且漏洞库可用；构建机联网即可，离线构建机可先 `trivy image --download-db-only`
#   预置缓存后加 `TRIVY_SKIP_DB_UPDATE=1`。缺 trivy / 缺镜像时**逐项记 SKIP**，不落空文件冒充。
#
# 退出码：0=产物已生成（可能含 SKIP 项），1=关键步骤失败，2=环境不满足
# ============================================================================

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 2

OUT=""
WITH_IMAGES=0
WITH_JARS=0
WITH_SBOM=0
COMPOSE_ONLY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --out) shift; OUT="$1" ;;
    --with-images) WITH_IMAGES=1 ;;
    --with-jars) WITH_JARS=1 ;;
    --with-sbom) WITH_SBOM=1 ;;
    --compose-images) COMPOSE_ONLY=1 ;;
    # 打印文件头部的连续注释块。不要用固定行号（sed -n '22,44p'）——
    # 头部每加一行就会错位，实测原写法会把 set/case 等代码行当帮助打印出来。
    -h|--help) awk 'NR>1 && /^#/ {print; next} NR>1 && !/^#/ {exit}' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数：$1（--help）" >&2; exit 2 ;;
  esac
  shift
done

TS="$(date +%Y%m%d-%H%M%S)"
[ -z "$OUT" ] && OUT="$ROOT/build/delivery-bundle-$TS"
mkdir -p "$OUT/charts" "$OUT/images" "$OUT/jars" "$OUT/scripts" "$OUT/evidence" || { echo "无法创建输出目录 $OUT" >&2; exit 2; }

CHART_DIR="$ROOT/deploy/helm"
COMPOSE_FILE="$ROOT/docker-compose.prod.yml"
VALUES_PROD="$ROOT/deploy/helm/values-prod.yaml"
SKIPS=""; N_SKIP=0

skip() { SKIPS="$SKIPS$1\n"; N_SKIP=$((N_SKIP + 1)); }

# ---------------------------------------------------------------------------
# 0. 版本与来源
# ---------------------------------------------------------------------------
CHART_VER="$(grep -E '^version:' "$CHART_DIR/Chart.yaml" 2>/dev/null | head -1 | awk '{print $2}')"
APP_VER="$(grep -E '^appVersion:' "$CHART_DIR/Chart.yaml" 2>/dev/null | head -1 | tr -d '"' | awk '{print $2}')"
GIT_SHA="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
GIT_SHORT="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
# 构建来源可复核性：在 PR 分支的 worktree 上构建时 HEAD 是分支 commit，
# squash 合并后该对象不可达（实测 2026-12-08 的包 manifest.gitSha=d959b71a 已不可达）。
# 故额外记录 merge-base（永远可从 master 复核）+ HEAD 是否已在 master 祖先链上。
# 注意：不改 gitSha 本身——它是「构建时 HEAD」这个事实，改了就成了伪造。
GIT_BASE="$(git merge-base HEAD origin/master 2>/dev/null || echo unknown)"
GIT_ON_MASTER=false
if git merge-base --is-ancestor HEAD origin/master 2>/dev/null; then
  GIT_ON_MASTER=true
fi
[ -z "$CHART_VER" ] && CHART_VER="unknown"

echo "== 私有化交付包生成 =="
echo "版本(chart/app): $CHART_VER / ${APP_VER:-unknown}"
echo "提交: $GIT_SHORT"
echo "输出: $OUT"

# ---------------------------------------------------------------------------
# 1. helm chart 包
# ---------------------------------------------------------------------------
CHART_TGZ=""
if command -v helm >/dev/null 2>&1; then
  if (cd "$CHART_DIR" && helm package . --destination "$OUT/charts" >/dev/null 2>&1); then
    CHART_TGZ="$(ls -1 "$OUT/charts"/*.tgz 2>/dev/null | head -1)"
    echo "chart: 已打包 ${CHART_TGZ#$OUT/}"
  else
    echo "chart: 打包失败（helm package 报错）" >&2
    (cd "$CHART_DIR" && helm package . --destination "$OUT/charts") 2>&1 | tail -n 5
    exit 1
  fi
else
  skip "helm 未安装 ⇒ 无 chart 包（交付方需自带 helm）"
  echo "chart: SKIP（无 helm）"
fi

# ---------------------------------------------------------------------------
# 2. 镜像清单
# ---------------------------------------------------------------------------
IMAGES_FILE="$OUT/images.lock"
: > "$IMAGES_FILE"

add_image() { # add_image <image> <source>
  [ -z "$1" ] && return 0
  grep -qxF "$1" "$IMAGES_FILE" && return 0
  printf '%s\t%s\n' "$1" "$2" >> "$IMAGES_FILE"
}

if [ "$COMPOSE_ONLY" -eq 0 ]; then
  RENDER="$OUT/helm-render.yaml"
  if command -v helm >/dev/null 2>&1; then
    if helm template nexus-chain "$CHART_DIR" -f "$VALUES_PROD" > "$RENDER" 2>/dev/null; then
      grep -E '^[[:space:]]*image:' "$RENDER" | sed 's/^[[:space:]]*image:[[:space:]]*//' | tr -d '"' | sort -u | while read -r img; do
        add_image "$img" "helm:deploy/helm+values-prod.yaml"
      done
      echo "images: helm 路径已渲染（$(grep -cE '^[[:space:]]*image:' "$RENDER") 处 image 声明）"
    else
      skip "helm template 渲染失败 ⇒ helm 路径镜像清单缺失"
      echo "images: helm 渲染失败（SKIP）"
    fi
  else
    skip "helm 未安装 ⇒ 无 helm 路径镜像清单"
  fi
fi

if [ -f "$COMPOSE_FILE" ]; then
  grep -E '^[[:space:]]*image:' "$COMPOSE_FILE" | sed 's/^[[:space:]]*image:[[:space:]]*//' | tr -d '"' | grep -v '^\${' | sort -u | while read -r img; do
    add_image "$img" "compose:docker-compose.prod.yml"
  done
  echo "images: compose 路径已收录"

  # compose 里「只有 build:、没有 image:」的服务（如 zk-groth16-service）：它们没有可 docker save 的
  # 预构建镜像，tar 路径无法覆盖。这里显式枚举，并只保留「镜像清单里找不到同名仓库」的那些
  # （nexus-core 等虽也 build:，但 helm 路径已有预构建镜像 ⇒ 不算缺失），记 SKIP 避免
  # images.lock「看起来齐了、实际缺服务」误导交付方（2026-12-18 冷加载实测暴露）。
  BUILD_ONLY_ALL="$(
    awk '
      /^  [A-Za-z0-9_.-]+:[[:space:]]*$/ { if (svc != "" && hasbuild && !hasimage) print svc; svc=$1; sub(":","",svc); hasbuild=0; hasimage=0; next }
      /^[[:space:]]*build:/ { hasbuild=1 }
      /^[[:space:]]*image:/ { hasimage=1 }
      END { if (svc != "" && hasbuild && !hasimage) print svc }
    ' "$COMPOSE_FILE" 2>/dev/null
  )"
  BUILD_ONLY_MISSING=""
  for s in $BUILD_ONLY_ALL; do
    # 归一化：去掉副本序号后缀（mpc-engine-0 → mpc-engine），再查镜像清单是否已有对应仓库
    base="${s%-[0-9]*}"
    grep -qE "(^|/)${base}(:|@)" "$IMAGES_FILE" || BUILD_ONLY_MISSING="$BUILD_ONLY_MISSING $s"
  done
  BUILD_ONLY_MISSING="$(printf '%s' "$BUILD_ONLY_MISSING" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
  if [ -n "$BUILD_ONLY_MISSING" ]; then
    N_BO="$(printf '%s\n' "$BUILD_ONLY_MISSING" | wc -l | tr -d ' ')"
    echo "images: compose 有 $N_BO 个仅源码构建且无预构建镜像的服务（tar 路径不覆盖）："
    printf '  - %s\n' $BUILD_ONLY_MISSING
    skip "compose build-only 服务需构建机产出镜像后方可离线：$(printf '%s ' $BUILD_ONLY_MISSING)"
  fi
fi

N_IMAGES="$(wc -l < "$IMAGES_FILE" | tr -d ' ')"
echo "images: 合计 $N_IMAGES 个（见 images.lock）"

# ---------------------------------------------------------------------------
# 3. 依赖清单（机器可读）
# ---------------------------------------------------------------------------
DEP_FILE="$OUT/dependencies.lock"
{
  echo "# NexusChain 私有化交付依赖清单（机器可读）"
  echo "chart_version=$CHART_VER"
  echo "app_version=${APP_VER:-unknown}"
  echo "git_sha=$GIT_SHA"
  echo "generated_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "jdk_required=17"
  echo "gradle_required=8.14"
  echo "rust_required=only-for-mpc-engine"
  echo "helm_chart_path=deploy/helm"
  echo "values_prod=deploy/helm/values-prod.yaml"
  echo "compose_file=docker-compose.prod.yml"
  echo "env_manifest=.env.prod.example"
  echo "self_check=scripts/doctor.sh"
  echo "acceptance=scripts/acceptance-e2e.sh"
  echo "upgrade_drill=scripts/upgrade-rollback-drill.sh"
  echo ""
  echo "# image<TAB>source"
  cat "$IMAGES_FILE"
  if [ -n "${BUILD_ONLY_MISSING:-}" ]; then
    echo ""
    echo "# compose build-only 服务（无预构建镜像；离线前需在构建机产出镜像）"
    printf '%s\n' "$BUILD_ONLY_MISSING" | sed 's/^/build_only_service=/'
  fi
} > "$DEP_FILE"

# ---------------------------------------------------------------------------
# 4. 预构建 jar（--with-jars）
# ---------------------------------------------------------------------------
# 为什么必须带 jar：docker-compose.prod.yml 里 nexus-* 服务全是 `build:`（从源码构建），
# 离线客户机若没有源码树 + Gradle/Rust 缓存就装不出来 ⇒ 交付包必须给**预构建产物**。
JAR_FILE="$OUT/jars.lock"
: > "$JAR_FILE"
if [ "$WITH_JARS" -eq 1 ]; then
  N_JAR=0
  for j in nexus-gateway nexus-api-gateway nexus-core nexus-bridge \
           nexus-wallet-service nexus-signing-service nexus-settlement \
           nexus-analytics nexus-compliance nexus-oracle; do
    # 统一 jar 搜索：monorepo 嵌套布局（nexus-core/nexus-core/）也兼容
    src=""
    for base in "$ROOT/$j/build/libs" "$ROOT/$j/$j/build/libs" "$ROOT/$j/build/libs/"; do
      [ -d "$base" ] || continue
      src="$(ls -1 "$base"/*.jar 2>/dev/null | grep -v -- '-sources\.jar$' | grep -v -- '-javadoc\.jar$' | sort -V | tail -1)"
      [ -n "$src" ] && break
    done
    if [ -z "$src" ]; then
      skip "$j 无预构建 jar（先 ./gradlew :$j:bootJar 或 :$j:fatJar）"
      continue
    fi
    cp "$src" "$OUT/jars/" 2>/dev/null || continue
    printf '%s\t%s\t%s\n' "$(basename "$src")" "$j" "$(sha256sum "$src" | awk '{print $1}')" >> "$JAR_FILE"
    N_JAR=$((N_JAR + 1))
  done
  echo "jars: 导出 $N_JAR 个预构建 jar（见 jars.lock）"
  [ "$N_JAR" -eq 0 ] && skip "未找到任何预构建 jar ⇒ 交付包不含裸进程安装路径"
else
  skip "未指定 --with-jars ⇒ 交付包不含预构建 jar（离线机需自备源码+Gradle 缓存）"
fi

# 依赖清单补记 jar 段（jar 在上一步才采集）
{
  echo ""
  echo "# jar<TAB>module<TAB>sha256"
  cat "$JAR_FILE" 2>/dev/null
} >> "$DEP_FILE"

# ---------------------------------------------------------------------------
# 5. 验收脚本 + 许可证/安全证据（始终随包）
# ---------------------------------------------------------------------------
# scripts/：交付方拿到包即可自证（体检 / 端到端 / 升级回滚演练 / 纳管任务入口 / 全部自检脚本）
# （整目录带过去：doctor.sh 会跑 14 项自检，缺脚本会记 SKIP，但交付方拿到全量才有体检价值）
if [ -d "$ROOT/scripts" ]; then
  (cd "$ROOT" && find scripts -type f ! -path '*/__pycache__/*' ! -name '*.pyc' -print0) \
    | while IFS= read -r -d '' f; do
        mkdir -p "$OUT/$(dirname "$f")" 2>/dev/null
        cp "$ROOT/$f" "$OUT/$f" 2>/dev/null
      done
fi
N_SCRIPTS="$(find "$OUT/scripts" -type f 2>/dev/null | wc -l | tr -d ' ')"
echo "scripts: 随包脚本 $N_SCRIPTS 个（含全部自检脚本与纳管入口）"

# 根级交付件：env 模板 + compose 清单 + prometheus 配置（交付方要照着填；prod-env 自检也靠它们）
# 注意：docker-compose.prod.yml 会 bind mount ./prometheus.yml 与 ./deploy/ 下的初始化脚本/配置
# （mysql init、redis.conf、seata），不随包复制则客户机 compose 路径直接起不来（2026-12-18 冷加载实测暴露）。
for f in .env.prod.example docker-compose.prod.yml prometheus.yml; do
  [ -f "$ROOT/$f" ] && cp "$ROOT/$f" "$OUT/$f" 2>/dev/null
done

# docs/delivery：离线安装 SOP 与验收清单必须随包。
# 2026-12-26 跨线评估实证：脚本结尾提示客户按 docs/delivery/offline-install.md 安装，
# 但旧流程从未复制该文件，包内根本没有这条路径；验收清单同理。
N_DOCS=0
for f in docs/delivery/offline-install.md docs/delivery/acceptance-checklist.md; do
  if [ -f "$ROOT/$f" ] && mkdir -p "$OUT/$(dirname "$f")" 2>/dev/null && cp "$ROOT/$f" "$OUT/$f" 2>/dev/null; then
    N_DOCS=$((N_DOCS + 1))
  else
    skip "$f 缺失或复制失败 ⇒ 交付包文档不完整"
  fi
done
echo "docs: 随包交付文档 $N_DOCS 份"

# version.properties：scripts/prod_prepare.py 的 release_tag() 据此推导 NEX_IMAGE_TAG；
# 包内缺它时 prod-prepare 报「缺少版本文件」（2026-12-25 v6 包冷加载实测暴露）。
VERSION_PROPS="nexus-core/nexus-core/src/main/resources/version.properties"
if [ -f "$ROOT/$VERSION_PROPS" ]; then
  mkdir -p "$OUT/$(dirname "$VERSION_PROPS")" 2>/dev/null
  cp "$ROOT/$VERSION_PROPS" "$OUT/$VERSION_PROPS" 2>/dev/null
  echo "version.properties: 随包（prod-prepare 版本口径）"
else
  skip "$VERSION_PROPS 不存在 ⇒ prod-prepare 无法推导镜像 tag"
fi

# deploy/ 整目录：compose 的 bind mount 源（初始化 SQL / redis.conf / seata 配置等）。
# 只复制存在且非空的文件；空目录记 SKIP，不冒充已交付。
if [ -d "$ROOT/deploy" ]; then
  (cd "$ROOT" && find deploy -type f -print0) | while IFS= read -r -d '' f; do
    mkdir -p "$OUT/$(dirname "$f")" 2>/dev/null
    cp "$ROOT/$f" "$OUT/$f" 2>/dev/null
  done
fi
if [ -z "$(find "$OUT/deploy" -type f -print 2>/dev/null | head -1)" ]; then
  skip "deploy/ 无可复制文件 ⇒ compose 路径的 mysql init / redis.conf / seata 配置缺失"
else
  echo "deploy: 随包配置 $(find "$OUT/deploy" -type f 2>/dev/null | wc -l | tr -d ' ') 个文件"
fi

# evidence/：许可证声明 + 已知风险/豁免账 + 依赖清单
# （私有化交付必问「你们豁免了什么、许可怎么声明」——这些必须在包里，不能只在仓库里）
for e in LICENSE NOTICE .trivyignore \
         nexus-core/LICENSE \
         config/trivy-baseline.json \
         config/dependency-check-baseline.json \
         scripts/java-dependencies.json; do
  if [ -f "$ROOT/$e" ]; then
    mkdir -p "$OUT/evidence/$(dirname "$e")" 2>/dev/null
    cp "$ROOT/$e" "$OUT/evidence/$e" 2>/dev/null
  fi
done
N_EVID="$(find "$OUT/evidence" -type f 2>/dev/null | wc -l | tr -d ' ')"
echo "evidence: 许可证/安全基线/依赖清单 $N_EVID 份"

# ---------------------------------------------------------------------------
# 6. 可选：镜像 tar
# ---------------------------------------------------------------------------
if [ "$WITH_IMAGES" -eq 1 ]; then
  if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
    SAVED=0; MISSING=0
    while read -r img _; do
      [ -z "$img" ] && continue
      safe="$(printf '%s' "$img" | tr '/:' '__')"
      if docker image inspect "$img" >/dev/null 2>&1; then
        docker save -o "$OUT/images/$safe.tar" "$img" >/dev/null 2>&1 && SAVED=$((SAVED + 1)) || MISSING=$((MISSING + 1))
      else
        MISSING=$((MISSING + 1))
      fi
    done < "$IMAGES_FILE"
    echo "images.tar: 导出 $SAVED 个，缺失（本地无该镜像）$MISSING 个"
    [ "$MISSING" -gt 0 ] && skip "本地缺 $MISSING 个镜像 ⇒ 离线包不完整，需在有镜像的机器上重跑 --with-images"
  else
    skip "docker 不可用（未安装或 daemon 未起）⇒ 未导出镜像 tar"
    echo "images.tar: SKIP（docker 不可用）"
  fi
else
  skip "未指定 --with-images ⇒ 交付包不含镜像 tar"
fi

# ---------------------------------------------------------------------------
# 7. 可选：SBOM（--with-sbom）
# ---------------------------------------------------------------------------
# 必须放在镜像 tar 段之后：镜像层 SBOM 依赖 images/*.tar 已落盘。
# 缺 trivy / 缺镜像 / 单个镜像失败，一律记 SKIP 或 .failed，绝不落空文件冒充 SBOM。
SBOM_ENABLED=false
SBOM_FS=0
SBOM_FS_BOOL=false
SBOM_IMG=0
SBOM_IMG_TOTAL=0
if [ "$WITH_SBOM" -eq 1 ]; then
  SBOM_ENABLED=true
  if command -v trivy >/dev/null 2>&1; then
    SBOM_DIR="$OUT/evidence/sbom"
    mkdir -p "$SBOM_DIR" 2>/dev/null
    TRIVY_DB_ARGS=""
    [ "${TRIVY_SKIP_DB_UPDATE:-0}" = "1" ] && TRIVY_DB_ARGS="--skip-db-update"

    # ① 文件系统层：jar + 依赖清单。
    # --skip-dirs images 必须加：trivy fs 会把 images/*.tar 当普通归档解包扫描，
    # 19 个镜像 tar 动辄数 GB，实测会把这一步拖到不可接受（且镜像层另有专门扫描）。
    if trivy fs $TRIVY_DB_ARGS --format cyclonedx --quiet \
         --skip-dirs "$OUT/images" --skip-dirs "$SBOM_DIR" \
         --output "$SBOM_DIR/fs-cyclonedx.json" "$OUT" >/dev/null 2>&1 \
       && [ -s "$SBOM_DIR/fs-cyclonedx.json" ]; then
      SBOM_FS=1
      SBOM_FS_BOOL=true
      echo "sbom: 文件系统层 → evidence/sbom/fs-cyclonedx.json"
    else
      skip "trivy fs 生成 SBOM 失败 ⇒ 文件系统层 SBOM 缺失（查 trivy 版本/漏洞库；离线可预置缓存后设 TRIVY_SKIP_DB_UPDATE=1）"
      echo "sbom: 文件系统层 SKIP"
    fi

    # ② 镜像层：逐 images/*.tar。
    # 必须用 `trivy image --input`：trivy fs 不会解析镜像 tar 内的包，只有它才出镜像组件 SBOM。
    N_IMG_FAIL=0
    for t in "$OUT/images"/*.tar; do
      [ -f "$t" ] || continue
      SBOM_IMG_TOTAL=$((SBOM_IMG_TOTAL + 1))
      name="$(basename "$t" .tar)"
      dst="$SBOM_DIR/image-$name.json"
      if trivy image $TRIVY_DB_ARGS --input "$t" --format cyclonedx --quiet > "$dst" 2>/dev/null && [ -s "$dst" ]; then
        SBOM_IMG=$((SBOM_IMG + 1))
      else
        # 不用 rm（部分环境会拦 rm）：改名留证，且 *.json.failed 不会被当成 SBOM 消费
        [ -f "$dst" ] && mv "$dst" "$dst.failed" 2>/dev/null
        N_IMG_FAIL=$((N_IMG_FAIL + 1))
      fi
    done
    if [ "$SBOM_IMG_TOTAL" -eq 0 ]; then
      skip "交付包未含镜像 tar（未用 --with-images 或本地无镜像）⇒ 无镜像层 SBOM"
      echo "sbom: 镜像层 SKIP（无镜像 tar）"
    else
      echo "sbom: 镜像层 $SBOM_IMG/$SBOM_IMG_TOTAL 个"
      if [ "$N_IMG_FAIL" -gt 0 ]; then
        skip "有 $N_IMG_FAIL/$SBOM_IMG_TOTAL 个镜像 SBOM 生成失败 ⇒ 见 evidence/sbom/*.json.failed"
      fi
    fi
  else
    skip "未安装 trivy ⇒ 未生成 SBOM（--with-sbom 需要 trivy）"
    echo "sbom: SKIP（无 trivy）"
  fi
else
  skip "未指定 --with-sbom ⇒ 交付包不含 SBOM"
fi

# ---------------------------------------------------------------------------
# 8. manifest + 校验和
# ---------------------------------------------------------------------------
MANIFEST="$OUT/manifest.json"
{
  printf '{\n'
  printf '  "name": "nexuschain-private-delivery-bundle",\n'
  printf '  "chartVersion": "%s",\n' "$CHART_VER"
  printf '  "appVersion": "%s",\n' "${APP_VER:-unknown}"
  printf '  "gitSha": "%s",\n' "$GIT_SHA"
  printf '  "gitBase": "%s",\n' "$GIT_BASE"
  printf '  "gitShaReachableFromMaster": %s,\n' "$GIT_ON_MASTER"
  printf '  "generatedAt": "%s",\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  printf '  "sbom": {"enabled": %s, "filesystem": %s, "images": %s, "imagesTotal": %s},\n' \
    "$SBOM_ENABLED" "$SBOM_FS_BOOL" "$SBOM_IMG" "$SBOM_IMG_TOTAL"
  printf '  "images": [\n'
  first=1
  while read -r img src; do
    [ -z "$img" ] && continue
    [ $first -eq 0 ] && printf ',\n'
    first=0
    printf '    {"image": "%s", "source": "%s"}' "$img" "$src"
  done < "$IMAGES_FILE"
  printf '\n  ],\n'
  printf '  "imageCount": %s,\n' "$N_IMAGES"
  printf '  "contains": ["charts", "scripts", "docs", "evidence", "images.lock", "dependencies.lock", "manifest.json", "SHA256SUMS", "helm-render.yaml"],\n'
  printf '  "skips": [\n'
  first=1
  printf '%b' "$SKIPS" | while IFS= read -r line; do
    [ -z "$line" ] && continue
    [ $first -eq 0 ] && printf ',\n'
    first=0
    printf '    "%s"' "$(printf '%s' "$line" | sed 's/"/\\"/g')"
  done
  printf '\n  ]\n}\n'
} > "$MANIFEST"

(cd "$OUT" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS 2>/dev/null)

echo
echo "== 产物 =="
(cd "$OUT" && find . -type f | sort | sed 's/^\.\//    /')
echo
echo "校验和: $OUT/SHA256SUMS"
if [ "$N_SKIP" -gt 0 ]; then
  echo "SKIP 项（缺前置，不等于通过）："
  printf '%b' "$SKIPS" | sed 's/^/  /'
fi
echo
echo "交付方下一步：把本目录整体拷到目标环境 → 按包内 docs/delivery/offline-install.md 安装"

# An explicitly requested artifact layer must be complete. Previously
# `--with-jars` / `--with-images` only recorded a skip when nothing was found
# and still exited 0, so an "offline bundle" could be published without any
# jar or image tar and look successful.
if [ "$WITH_JARS" -eq 1 ] && [ "${N_JAR:-0}" -lt 10 ]; then
  echo "ERROR: --with-jars 要求 10 个服务 jar，实际只收集到 ${N_JAR:-0} 个" >&2
  exit 3
fi
if [ "$WITH_IMAGES" -eq 1 ] && [ "${SAVED:-0}" -ne "${N_IMAGES:-0}" ]; then
  echo "ERROR: --with-images 要求 ${N_IMAGES:-0} 个镜像 tar，实际只导出 ${SAVED:-0} 个" >&2
  exit 3
fi
exit 0
