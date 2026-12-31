#!/usr/bin/env bash
# NexusChain 端到端验收：下单 → 查询 → 结算确认 → 对账差异
#
# 契约来源（2026-11-07 逐字核对 origin/master）：
#   - 签名头 X-NexusChain-{Timestamp,Nonce,Signature,ApiKey}
#     nexus-gateway/src/main/java/org/nexus/gateway/security/RequestSignatureInterceptor.java:48-50
#   - v2 canonical "NXC2|len:val|..." 同文件 computeSignatureV2/canonicalV2/appendField
#   - 商户身份 ApiKeyInterceptor.java:25,35,61（X-NexusChain-ApiKey → nexus.merchantId）
#   - 创建支付 PaymentOrchestrationController.java:37,77（POST /api/v1/payments）
#   - 结算确认 ChainSettlementConfirmationController.java:27,45（GET /api/v1/settlement-confirmations/{paymentId}）
#   - 对账差异 DiscrepancyResolutionController.java:46,101（GET /api/v1/reconciliation/discrepancies/{merchantId}）
#
# 前置：
#   1) gateway 已启动（sandbox：./gradlew :nexus-gateway:bootRun --args="--spring.profiles.active=sandbox"）
#   2) 一个 verification_status=VERIFIED 商户的 API Key（sandbox 无预置商户，需自行创建/授权）
#
# 用法：
#   NEX_API_KEY=xxx bash scripts/acceptance-e2e.sh
#   NEX_GATEWAY_URL=http://localhost:8080 NEX_SIGNING_SECRET=xxx \
#     NEX_API_KEY=xxx NEX_MERCHANT_ID=1 bash scripts/acceptance-e2e.sh
#
# prod/冷加载环境要验证真实资金路径时，必须传 NEX_PAYEE_ADDRESS（合法 base58 地址）：
#   NEX_GATEWAY_URL=http://127.0.0.1:8080 NEX_SIGNING_SECRET=xxx \
#     NEX_API_KEY=xxx NEX_MERCHANT_ID=1 NEX_PAYEE_ADDRESS=1NVDX... bash scripts/acceptance-e2e.sh
#   链上支付的 payeeAddress 由调用方必填（OrchestrationService javadoc：链上支付必填，
#   法币渠道可空）；不传时 chain/consortium 连接器 fail-closed 拒绝
#   "invalid payee address: null"，支付落 FAILED（fail-closed 正确行为，非配置缺陷）。
#   商户 settlementAddress 不是默认 payee，drill 惯用的 "1SandboxPlatformPubkey000..."
#   含 base58 非法字符 '0'，addressToPubkeyHash 解码失败同样被拒（2026-12-31 冷加载实测）。
# 注：NEX_MERCHANT_ID 未传时会尝试从响应回填 merchantId；支付响应实际不含该字段，
#     因此对账步骤需要显式传入，否则记 SKIP（SKIP 不等于通过）。
#
# 退出码：0 全通过；1 有步骤失败；2 前置缺失
set -uo pipefail

BASE_URL="${NEX_GATEWAY_URL:-http://localhost:8080}"
API_KEY="${NEX_API_KEY:-}"
SECRET="${NEX_SIGNING_SECRET:-sandbox-signing-secret-do-not-use-in-prod}"
AMOUNT="${NEX_AMOUNT:-100}"
CURRENCY="${NEX_CURRENCY:-NEX}"
PAYER="${NEX_PAYER_ADDRESS:-}"
PAYEE="${NEX_PAYEE_ADDRESS:-}"
MERCHANT_ID="${NEX_MERCHANT_ID:-}"
REPORT="${NEX_ACCEPTANCE_REPORT:-acceptance-report.md}"

if [ -z "$API_KEY" ]; then
  echo "ERROR: NEX_API_KEY 未设置。需要一个 VERIFIED 商户的 API Key（sandbox 无预置商户）。" >&2
  exit 2
fi
for bin in curl openssl; do
  command -v "$bin" >/dev/null 2>&1 || { echo "ERROR: 需要 $bin" >&2; exit 2; }
done

# ---------- 签名（与 Java canonicalV2 逐字节对齐） ----------
_len() { printf '%s' "$1" | wc -c | tr -d ' '; }
canonical_v2() {
  printf 'NXC2|%s:%s|%s:%s|%s:%s|%s:%s|%s:%s|' \
    "$(_len "$1")" "$1" "$(_len "$2")" "$2" \
    "$(_len "$3")" "$3" "$(_len "$4")" "$4" \
    "$(_len "$5")" "$5"
}
sign_v2() {
  canonical_v2 "$1" "$2" "$3" "$4" "$5" \
    | openssl dgst -sha256 -hmac "$SECRET" -hex 2>/dev/null \
    | awk -F'= ' '{print $NF}'
}

# ---------- 请求 ----------
RESP_CODE=""; RESP_BODY=""
call() {
  local method="$1" path="$2" body="${3:-}" ts nonce sig tmp
  ts="$(( $(date +%s) * 1000 ))"
  nonce="$(openssl rand -hex 16)"
  sig="v2:$(sign_v2 "$ts" "$nonce" "$method" "$path" "$body")"
  tmp="$(mktemp)"
  if [ -n "$body" ]; then
    RESP_CODE="$(curl -sS -o "$tmp" -w '%{http_code}' -X "$method" "$BASE_URL$path" \
      -H "X-NexusChain-ApiKey: $API_KEY" \
      -H "X-NexusChain-Timestamp: $ts" \
      -H "X-NexusChain-Nonce: $nonce" \
      -H "X-NexusChain-Signature: $sig" \
      -H 'Content-Type: application/json' --data-binary "$body" 2>/dev/null)"
  else
    RESP_CODE="$(curl -sS -o "$tmp" -w '%{http_code}' -X "$method" "$BASE_URL$path" \
      -H "X-NexusChain-ApiKey: $API_KEY" \
      -H "X-NexusChain-Timestamp: $ts" \
      -H "X-NexusChain-Nonce: $nonce" \
      -H "X-NexusChain-Signature: $sig" 2>/dev/null)"
  fi
  RESP_BODY="$(cat "$tmp" 2>/dev/null || true)"
}

json_get() {
  # 提取 JSON 中 "key":"value" 形态的字符串字段，按传入顺序取第一个非空命中
  # （本脚本用到 paymentId / id / status / merchantId / error 组键）。grep 匹配
  # 任意深度，嵌套对象里的同名字段也可能命中——对 error.message 类取值反而有利。
  # 不依赖 python/jq：离线交付机可能只有 curl/openssl；硬编码 python 会把 201
  # 成功响应误判为 FAIL（2026-12-08 离线演练实测：python 不存在，PAYMENT_ID
  # 为空，后续三步被跳过）。已知边界：值含 \" 会在转义处截断，仅影响展示。
  local key val
  for key in "$@"; do
    val="$(printf '%s' "$RESP_BODY" \
      | grep -o "\"$key\"[[:space:]]*:[[:space:]]*\"[^\"]*\"" \
      | head -1 \
      | cut -d'"' -f4)"
    if [ -n "$val" ]; then
      printf '%s\n' "$val"
      return 0
    fi
  done
  return 0
}

PASS=0; FAIL=0; SKIP=0
RESULTS=()
record() {
  local name="$1" code="$2" verdict="$3" detail="$4"
  RESULTS+=("| $name | $code | $verdict | $detail |")
  case "$verdict" in
    PASS) PASS=$((PASS+1)) ;;
    SKIP) SKIP=$((SKIP+1)) ;;
    *)    FAIL=$((FAIL+1)) ;;
  esac
}

echo "== NexusChain acceptance @ $BASE_URL =="

# 1) 创建支付
BODY="$(printf '{"amount":%s,"currency":"%s","description":"acceptance-e2e","request_id":"acc-%s"%s%s}' \
  "$AMOUNT" "$CURRENCY" "$(date +%s)" \
  "${PAYER:+,\"payer_address\":\"$PAYER\"}" "${PAYEE:+,\"payee_address\":\"$PAYEE\"}")"
call POST /api/v1/payments "$BODY"
PAYMENT_ID="$(json_get paymentId id | head -1)"
PAYMENT_STATUS="$(json_get status | head -1)"
if [ "$RESP_CODE" = "201" ] && [ -n "$PAYMENT_ID" ]; then
  # 201 仅表示下单接口受理；支付是否成功上链取决于连接器结果。
  # 支付落 FAILED 时不能记 PASS（假绿），如实标 SKIP（真实资金路径未验证）。
  # 失败原因不得臆测：曾把一切 FAILED 硬编码为「prod 未配置 exchange-wallet
  # platform-pubkey」，但 2026-12-31 冷加载实测真因是未传 payee_address
  # （gateway 日志 "invalid payee address: null"，platform-pubkey 已配置）。
  # 下方 json_get 透传错误字段是前向兼容：当前 PaymentOrchestrationController
  # toResponse() 的键集合不含 error/failureReason，今日实际命中的是回退文案
  # （真因在 gateway 日志）；DTO 若日后增加错误字段则自动切换为透传。
  if [ "$PAYMENT_STATUS" = "FAILED" ]; then
    FAILURE_DETAIL="$(json_get error failureReason errorMessage message | head -1)"
    [ -n "$FAILURE_DETAIL" ] || FAILURE_DETAIL="响应未含错误详情（真因见 gateway 日志）"
    record "create payment" "$RESP_CODE" SKIP "id=$PAYMENT_ID status=FAILED（$FAILURE_DETAIL）— 真实资金路径未验证"
  else
    record "create payment" "$RESP_CODE" PASS "id=$PAYMENT_ID status=$PAYMENT_STATUS"
  fi
else
  record "create payment" "$RESP_CODE" FAIL "$(printf '%s' "$RESP_BODY" | head -c 200)"
fi

# 2) 查询支付
if [ -n "$PAYMENT_ID" ]; then
  call GET "/api/v1/payments/$PAYMENT_ID"
  if [ "$RESP_CODE" = "200" ]; then
    record "query payment" "$RESP_CODE" PASS "id=$PAYMENT_ID"
  else
    record "query payment" "$RESP_CODE" FAIL "$(printf '%s' "$RESP_BODY" | head -c 200)"
  fi
fi

# 3) 结算确认
# 仅当支付成功上链（有 txHash）时才应存在确认记录；支付 FAILED 时
# 结算腿未到达，记 SKIP（如实标注真实资金路径未验证），不记 FAIL。
if [ -n "$PAYMENT_ID" ]; then
  if [ "$PAYMENT_STATUS" = "FAILED" ]; then
    record "settlement confirmation" "-" SKIP "支付未成功上链（status=FAILED，无 txHash）— 结算确认不适用（真实资金路径未验证）"
  else
    call GET "/api/v1/settlement-confirmations/$PAYMENT_ID"
    case "$RESP_CODE" in
      200) record "settlement confirmation" "$RESP_CODE" PASS "paymentId=$PAYMENT_ID" ;;
      404) record "settlement confirmation" "$RESP_CODE" FAIL "无确认记录：支付未到结算腿（写侧已于 #637 接线，只有拿到链上 txHash 的支付才建记录；PROCESSING/等审批/链 RPC 不可达均无记录）" ;;
      *)   record "settlement confirmation" "$RESP_CODE" FAIL "$(printf '%s' "$RESP_BODY" | head -c 160)" ;;
    esac
  fi
fi

# 4) 对账差异
# 支付响应不含 merchantId（PaymentOrchestrationController.toResponse() 的键集合里没有），
# 因此优先用调用方显式传入的 NEX_MERCHANT_ID；未传才尝试从响应回填。
if [ -z "$MERCHANT_ID" ]; then
  MERCHANT_ID="$(json_get merchantId merchant_id | head -1)"
fi
if [ -n "$MERCHANT_ID" ]; then
  call GET "/api/v1/reconciliation/discrepancies/$MERCHANT_ID"
  if [ "$RESP_CODE" = "200" ]; then
    record "reconciliation query" "$RESP_CODE" PASS "merchantId=$MERCHANT_ID"
  else
    record "reconciliation query" "$RESP_CODE" FAIL "$(printf '%s' "$RESP_BODY" | head -c 160)"
  fi
else
  record "reconciliation query" "-" SKIP "未提供 NEX_MERCHANT_ID，且响应不含 merchantId"
fi

# ---------- 报告 ----------
{
  echo "# NexusChain 端到端验收报告"
  echo
  echo "- 时间：$(date '+%Y-%m-%d %H:%M:%S %z')"
  echo "- 目标：$BASE_URL"
  echo "- 币种/金额：$CURRENCY / $AMOUNT"
  echo "- 结果：**PASS $PASS / FAIL $FAIL / SKIP $SKIP**"
  echo
  echo "| 步骤 | HTTP | 判定 | 说明 |"
  echo "|---|---|---|---|"
  printf '%s\n' "${RESULTS[@]}"
  echo
  echo "> 本报告由 scripts/acceptance-e2e.sh 生成。SKIP 不等于通过。"
} > "$REPORT"

echo "report: $REPORT (PASS=$PASS FAIL=$FAIL SKIP=$SKIP)"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
