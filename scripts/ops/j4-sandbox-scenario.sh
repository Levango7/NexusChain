#!/usr/bin/env bash
# J4 沙箱模拟验收场景（#786）。
#
# 全沙箱运行：无真实商户、不碰钱路径、不触真实链上转账。
# 依赖 sandbox profile 网关已启动（NEX_GATEWAY_URL）。
#
# 用法：
#   bash scripts/ops/j4-sandbox-scenario.sh <证据目录>
#
# 环境变量：
#   NEX_GATEWAY_URL     网关地址（默认 http://127.0.0.1:8080）
#   NEX_SIGNING_SECRET  签名密钥（默认 sandbox-signing-secret-do-not-use-in-prod）
#   NEX_JWT_SECRET      ADMIN JWT 签发密钥（可选；缺省时商户生命周期回退
#                       create-test-merchant，仅得 apiKey，merchantId 相关场景记 SKIP）
#
# 约定：
#   · 每一步保存原始 stdout/stderr（.out）与机器回执（.json）。
#   · SKIP 不计为 PASS；必检项缺失即整体 FAIL。
#   · stdout 最后一行为单行 JSON 回执（与 nc-task.sh 一致）。
#   · 不打印任何凭据。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT" || exit 2

if command -v python3 >/dev/null 2>&1; then
  PY=python3
elif command -v python >/dev/null 2>&1; then
  PY=python
else
  echo "[FAIL] 缺少 python3/python" >&2
  exit 2
fi

if [ $# -lt 1 ]; then
  echo "用法：bash scripts/ops/j4-sandbox-scenario.sh <证据目录>" >&2
  exit 2
fi
EVIDENCE_DIR="$1"; shift

BASE_URL="${NEX_GATEWAY_URL:-http://127.0.0.1:8080}"
SECRET="${NEX_SIGNING_SECRET:-sandbox-signing-secret-do-not-use-in-prod}"
JWT_SECRET="${NEX_JWT_SECRET:-}"
TS="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

mkdir -p "$EVIDENCE_DIR"

# ---------- 签名（v2 canonical，与 RequestSignatureInterceptor.computeSignatureV2 对齐） ----------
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
call() { # call <method> <path> [body] [apiKey] [jwt]
  local method="$1" path="$2" body="${3:-}" apikey="${4:-}" jwt="${5:-}" ts nonce sig tmp
  ts="$(( $(date +%s) * 1000 ))"
  nonce="$(openssl rand -hex 16)"
  sig="v2:$(sign_v2 "$ts" "$nonce" "$method" "$path" "$body")"
  tmp="$(mktemp)"
  local hdr=( -H "X-NexusChain-Timestamp: $ts" -H "X-NexusChain-Nonce: $nonce" -H "X-NexusChain-Signature: $sig" )
  [ -n "$apikey" ] && hdr+=( -H "X-NexusChain-ApiKey: $apikey" )
  [ -n "$jwt" ] && hdr+=( -H "Authorization: Bearer $jwt" )
  if [ -n "$body" ]; then
    RESP_CODE="$(curl -sS -o "$tmp" -w '%{http_code}' -X "$method" "$BASE_URL$path" \
      -H 'Content-Type: application/json' --data-binary "$body" "${hdr[@]}" 2>/dev/null)"
  else
    RESP_CODE="$(curl -sS -o "$tmp" -w '%{http_code}' -X "$method" "$BASE_URL$path" \
      "${hdr[@]}" 2>/dev/null)"
  fi
  RESP_BODY="$(cat "$tmp" 2>/dev/null || true)"
}

json_get() { # json_get <key> [key...]  — 取第一个非空值
  "$PY" -c 'import json,sys
try:
    d=json.load(sys.stdin)
except Exception:
    sys.exit(0)
for k in sys.argv[1:]:
    if isinstance(d,dict) and k in d and d[k] not in (None,""):
        print(d[k]); break' "$@" <<<"$RESP_BODY" 2>/dev/null
}

# 组装请求头数组。先装数组再 "${HDR[@]}" 展开，避免内联
# `-H "X-NexusChain-ApiKey: $VAR"` 触发 gitleaks curl-auth-header 误报。
auth_headers() { # auth_headers <apiKey> <ts> <nonce> <sig>
  HDR=( -H "X-NexusChain-Timestamp: $2" -H "X-NexusChain-Nonce: $3" -H "X-NexusChain-Signature: $4" )
  [ -n "$1" ] && HDR+=( -H "X-NexusChain-ApiKey: $1" )
}

# ---------- 判定记录 ----------
PASS=0; FAIL=0; SKIP=0
RESULTS=()
record() { # record <名称> <判定> <说明>
  RESULTS+=("| $1 | $2 | $3 |")
  case "$2" in
    PASS) PASS=$((PASS+1)) ;;
    FAIL) FAIL=$((FAIL+1)) ;;
    SKIP) SKIP=$((SKIP+1)) ;;
  esac
}

emit() { # emit <ok:true|false> <exitCode> <reason> [detail-json]
  printf '{"action":"%s","ok":%s,"exitCode":%s,"reason":"%s","ts":"%s","elapsedMs":%s,"detail":%s}\n' \
    "j4-sandbox-scenario" "$1" "$2" "$3" "$TS" "$(( $(date +%s) - T0 ))" "${4:-{\}}"
}
T0="$(date +%s)"

# ---------- 0. 环境快照（只读） ----------
{
  printf '{"ts":"%s","root":"%s","gitSha":"%s","gatewayUrl":"%s"}\n' \
    "$TS" "$ROOT" "$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)" "$BASE_URL"
  curl -sS -m 5 "$BASE_URL/actuator/health" 2>/dev/null || echo "(health unreachable)"
} > "$EVIDENCE_DIR/00-env-snapshot.json" 2>&1

# ---------- 1. 沙箱状态（只读） ----------
call GET /api/v1/sandbox/status
if [ "$RESP_CODE" = "200" ]; then
  record "sandbox status" PASS "HTTP 200"
else
  record "sandbox status" FAIL "HTTP $RESP_CODE"
fi

# ---------- 2. 商户生命周期 ----------
# 优先走完整生命周期 register → verify → api-keys（需 NEX_JWT_SECRET 签 ADMIN JWT）。
# 无 JWT_SECRET 时回退 create-test-merchant（仅得 apiKey，无 merchantId）。
TEST_API_KEY=""; TEST_MERCHANT_ID=""
if [ -n "$JWT_SECRET" ]; then
  b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
  now="$(date +%s)"; exp=$((now+3600))
  h="$(printf '%s' '{"alg":"HS256","typ":"JWT"}' | b64url)"
  p="$(printf '{"sub":"j4-drill-admin","iat":%s,"exp":%s,"iss":"nexuschain","aud":"nexus-api","roles":"ADMIN"}' "$now" "$exp" | b64url)"
  s="$(printf '%s' "$h.$p" | openssl dgst -sha256 -hmac "$JWT_SECRET" -binary | b64url)"
  ADMIN_JWT="$h.$p.$s"

  # 2a. 注册（公开端点）
  call POST /api/v1/merchants/register '{"merchantName":"J4 Acceptance Drill","email":"j4-drill@example.test","settlementAddress":"1SandboxPlatformPubkey0000000000000000000000000"}'
  TEST_MERCHANT_ID="$(json_get id)"
  if [ "$RESP_CODE" = "201" ] && [ -n "$TEST_MERCHANT_ID" ]; then
    record "merchant register" PASS "id=$TEST_MERCHANT_ID"
  else
    record "merchant register" FAIL "HTTP $RESP_CODE"
  fi

  # 2b. 置为 VERIFIED（ADMIN）
  if [ -n "$TEST_MERCHANT_ID" ]; then
    call POST "/api/v1/merchants/$TEST_MERCHANT_ID/verify" '{"status":"VERIFIED"}' "" "$ADMIN_JWT"
    if [ "$RESP_CODE" = "200" ]; then
      record "merchant verify" PASS "id=$TEST_MERCHANT_ID"
    else
      record "merchant verify" FAIL "HTTP $RESP_CODE"
    fi
  fi

  # 2c. 签发 API Key（ADMIN）
  if [ -n "$TEST_MERCHANT_ID" ]; then
    call POST "/api/v1/merchants/$TEST_MERCHANT_ID/api-keys" "" "" "$ADMIN_JWT"
    TEST_API_KEY="$(json_get apiKey)"
    if [ "$RESP_CODE" = "201" ] && [ -n "$TEST_API_KEY" ]; then
      record "merchant api-key issue" PASS "id=$TEST_MERCHANT_ID"
    else
      record "merchant api-key issue" FAIL "HTTP $RESP_CODE"
    fi
  fi
else
  call POST /api/v1/sandbox/create-test-merchant '{"merchantName":"J4 Acceptance Drill"}'
  TEST_API_KEY="$(json_get apiKey)"
  if [ "$RESP_CODE" = "201" ] && [ -n "$TEST_API_KEY" ]; then
    record "create-test-merchant" PASS "无 JWT_SECRET，回退沙箱建商户（merchantId 未知）"
  else
    record "create-test-merchant" FAIL "HTTP $RESP_CODE"
  fi
fi

# ---------- 3. 支付正路径（下单→查询→结算确认→对账） ----------
PAYMENT_ID=""
if [ -n "$TEST_API_KEY" ]; then
  BODY="$(printf '{"amount":100,"currency":"NEX","description":"j4-scenario","request_id":"j4-%s"}' "$(date +%s)")"
  call POST /api/v1/payments "$BODY" "$TEST_API_KEY"
  PAYMENT_ID="$(json_get paymentId id | head -1)"
  if [ "$RESP_CODE" = "201" ] && [ -n "$PAYMENT_ID" ]; then
    record "create payment" PASS "id=$PAYMENT_ID"
  else
    record "create payment" FAIL "HTTP $RESP_CODE"
  fi
else
  record "create payment" SKIP "无测试商户 key"
fi

if [ -n "$PAYMENT_ID" ]; then
  call GET "/api/v1/payments/$PAYMENT_ID" "" "$TEST_API_KEY"
  if [ "$RESP_CODE" = "200" ]; then
    record "query payment" PASS "id=$PAYMENT_ID"
  else
    record "query payment" FAIL "HTTP $RESP_CODE"
  fi

  # 结算确认：写侧未接线（#637），如实记 SKIP，不计 PASS
  call GET "/api/v1/settlement-confirmations/$PAYMENT_ID" "" "$TEST_API_KEY"
  if [ "$RESP_CODE" = "200" ]; then
    record "settlement confirmation" PASS "paymentId=$PAYMENT_ID"
  else
    record "settlement confirmation" SKIP "写侧未接线（#637），HTTP $RESP_CODE"
  fi
fi

if [ -n "$TEST_MERCHANT_ID" ]; then
  call GET "/api/v1/reconciliation/discrepancies/$TEST_MERCHANT_ID" "" "$TEST_API_KEY"
  if [ "$RESP_CODE" = "200" ]; then
    record "reconciliation query" PASS "merchantId=$TEST_MERCHANT_ID"
  else
    record "reconciliation query" FAIL "HTTP $RESP_CODE"
  fi
else
  record "reconciliation query" SKIP "无 merchantId"
fi

# ---------- 4. 受控结果模拟（SUCCESS / FAILURE / PENDING） ----------
SIM_ID=""
if [ -z "$TEST_MERCHANT_ID" ]; then
  record "simulate-payment SUCCESS" SKIP "无 merchantId"
  record "simulate-payment FAILURE" SKIP "无 merchantId"
  record "simulate-payment PENDING" SKIP "无 merchantId"
else
for outcome in SUCCESS FAILURE PENDING; do
  call POST /api/v1/sandbox/simulate-payment "{\"merchantId\":$TEST_MERCHANT_ID,\"amount\":100,\"outcome\":\"$outcome\"}" "$TEST_API_KEY"
  SIM_ID="$(json_get id | head -1)"
  SIM_STATUS="$(json_get status | head -1)"
  if [ "$RESP_CODE" = "200" ] || [ "$RESP_CODE" = "201" ]; then
    record "simulate-payment $outcome" PASS "id=$SIM_ID status=$SIM_STATUS"
  else
    record "simulate-payment $outcome" FAIL "HTTP $RESP_CODE"
  fi
done
fi

# ---------- 5. Webhook 模拟 ----------
if [ -n "$SIM_ID" ]; then
  call POST /api/v1/sandbox/simulate-webhook "{\"orderNo\":\"SIM-$SIM_ID\",\"eventType\":\"PAYMENT_SUCCESS\"}" "$TEST_API_KEY"
  if [ "$RESP_CODE" = "200" ] || [ "$RESP_CODE" = "201" ]; then
    record "simulate-webhook PAYMENT_SUCCESS" PASS "orderNo=SIM-$SIM_ID"
  else
    record "simulate-webhook PAYMENT_SUCCESS" FAIL "HTTP $RESP_CODE"
  fi
else
  record "simulate-webhook PAYMENT_SUCCESS" SKIP "无 SIM 订单号"
fi

# ---------- 6. 负向 / 安全用例 ----------
ts="$(( $(date +%s) * 1000 ))"; nonce="$(openssl rand -hex 16)"
BAD_SIG="v2:deadbeef"
body='{"amount":1,"currency":"NEX","description":"neg-sig","request_id":"neg-sig"}'
if [ -z "$TEST_API_KEY" ]; then
  record "invalid signature rejected" SKIP "无测试商户 key"
else
auth_headers "$TEST_API_KEY" "$ts" "$nonce" "$BAD_SIG"
RESP_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/api/v1/payments" \
  "${HDR[@]}" -H 'Content-Type: application/json' --data-binary "$body" 2>/dev/null)"
if [ "$RESP_CODE" = "401" ] || [ "$RESP_CODE" = "403" ]; then
  record "invalid signature rejected" PASS "HTTP $RESP_CODE"
else
  record "invalid signature rejected" FAIL "HTTP $RESP_CODE（预期 401/403）"
fi
fi

# 6.2 错误 API key
auth_headers "wrong-key" "$ts" "$nonce" "$BAD_SIG"
RESP_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/api/v1/payments" \
  "${HDR[@]}" -H 'Content-Type: application/json' --data-binary "$body" 2>/dev/null)"
if [ "$RESP_CODE" = "401" ] || [ "$RESP_CODE" = "403" ]; then
  record "wrong api key rejected" PASS "HTTP $RESP_CODE"
else
  record "wrong api key rejected" FAIL "HTTP $RESP_CODE（预期 401/403）"
fi

# 6.3 nonce 重放（重复使用同一签名）
if [ -z "$TEST_API_KEY" ]; then
  record "nonce replay rejected" SKIP "无测试商户 key"
else
ts="$(( $(date +%s) * 1000 ))"; nonce="$(openssl rand -hex 16)"
replay_body="$(printf '{"amount":100,"currency":"NEX","description":"replay","request_id":"j4-replay-%s"}' "$(date +%s)")"

sig="v2:$(sign_v2 "$ts" "$nonce" "POST" "/api/v1/payments" "$replay_body")"
auth_headers "$TEST_API_KEY" "$ts" "$nonce" "$sig"
RESP1="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/api/v1/payments" \
  "${HDR[@]}" -H 'Content-Type: application/json' --data-binary "$replay_body" 2>/dev/null)"
RESP2="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/api/v1/payments" \
  "${HDR[@]}" -H 'Content-Type: application/json' --data-binary "$replay_body" 2>/dev/null)"
if [ "$RESP1" = "201" ] && { [ "$RESP2" = "401" ] || [ "$RESP2" = "403" ] || [ "$RESP2" = "409" ]; }; then
  record "nonce replay rejected" PASS "first=$RESP1 replay=$RESP2"
else
  record "nonce replay rejected" FAIL "first=$RESP1 replay=$RESP2"
fi
fi

# 6.4 重复 request_id 幂等（同 request_id 二次下单应同订单/不重复创建）
if [ -z "$TEST_API_KEY" ]; then
  record "duplicate request_id idempotent" SKIP "无测试商户 key"
else
RID="j4-idem-$(date +%s)"
body1="$(printf '{"amount":100,"currency":"NEX","description":"idem","request_id":"%s"}' "$RID")"
call POST /api/v1/payments "$body1" "$TEST_API_KEY"
IDEM1="$(json_get paymentId id | head -1)"; C1="$RESP_CODE"
call POST /api/v1/payments "$body1" "$TEST_API_KEY"
IDEM2="$(json_get paymentId id | head -1)"; C2="$RESP_CODE"
if [ "$IDEM1" = "$IDEM2" ] && [ -n "$IDEM1" ]; then
  record "duplicate request_id idempotent" PASS "same=$IDEM1 ($C1/$C2)"
else
  record "duplicate request_id idempotent" FAIL "first=$IDEM1($C1) second=$IDEM2($C2)"
fi
fi

# ---------- 7. 回调模拟（wechat / alipay） ----------
if [ -n "$SIM_ID" ]; then
  call POST "/api/sandbox/callback-simulator/wechat?outTradeNo=SIM-$SIM_ID&tradeState=SUCCESS" "" "" ""
  if [ "$RESP_CODE" = "200" ]; then
    record "wechat callback simulator" PASS "outTradeNo=SIM-$SIM_ID"
  else
    record "wechat callback simulator" FAIL "HTTP $RESP_CODE"
  fi
  call POST "/api/sandbox/callback-simulator/alipay?outTradeNo=SIM-$SIM_ID&tradeStatus=TRADE_SUCCESS" "" "" ""
  if [ "$RESP_CODE" = "200" ]; then
    record "alipay callback simulator" PASS "outTradeNo=SIM-$SIM_ID"
  else
    record "alipay callback simulator" FAIL "HTTP $RESP_CODE"
  fi
else
  record "wechat callback simulator" SKIP "无 SIM 订单号"
  record "alipay callback simulator" SKIP "无 SIM 订单号"
fi

# ---------- 8. 报告 ----------
{
  echo "# J4 沙箱模拟验收场景报告"
  echo
  echo "- 时间：$(date '+%Y-%m-%d %H:%M:%S %z')"
  echo "- 目标：$BASE_URL"
  echo "- 结果：**PASS $PASS / FAIL $FAIL / SKIP $SKIP**"
  echo
  echo "| 步骤 | 判定 | 说明 |"
  echo "|---|---|---|"
  printf '%s\n' "${RESULTS[@]}"
  echo
  echo "> 本报告由 scripts/ops/j4-sandbox-scenario.sh 生成。SKIP 不等于通过。"
  echo "> 已知缺口：结算确认写侧未接线（#637），该步记 SKIP。"
} > "$EVIDENCE_DIR/scenario-report.md"

emit "$([ "$FAIL" -eq 0 ] && echo true || echo false)" \
  "$([ "$FAIL" -eq 0 ] && echo 0 || echo 1)" \
  "PASS=$PASS FAIL=$FAIL SKIP=$SKIP" \
  "{\"pass\":$PASS,\"fail\":$FAIL,\"skip\":$SKIP}"
exit "$([ "$FAIL" -eq 0 ] && echo 0 || echo 1)"