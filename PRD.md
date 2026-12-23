# NexusChain Payment Orchestration - MVP PRD

> **历史文档状态（2026-12-20 复核）**：这是最初的 MVP 需求草案，不是当前产品范围或
> 交付状态的单一真源。当前产品范围见 [docs/product/scope.md](docs/product/scope.md)，
> 商业路径/资产边界与最新模块成熟度以 [README.md](README.md) 为准，交付形态以
> [docs/product/delivery-form-decision.md](docs/product/delivery-form-decision.md) §7 为准。
> 下文“Delivered/待实现”、商业目标与功能清单含明显过期内容（例如 GG20 已退役、
> connectors 写端点已实现、real-L1 仍未完成），引用前必须按当前代码与 README 重新核对。

## Table of Contents

- [1. Product Summary](#1-product-summary)
- [2. Target User (MVP)](#2-target-user-mvp)
- [3. MVP Feature List](#3-mvp-feature-list)
- [4. Core API Definition](#4-core-api-definition)
  - [4.1 Create Payment](#41-create-payment)
  - [4.2 Query Payment](#42-query-payment)
  - [4.3 List Payments](#43-list-payments)
  - [4.4 Connector Management (Admin)](#44-connector-management-admin)
  - [4.5 Routing Rules (Admin)](#45-routing-rules-admin)
- [5. Payment Status Lifecycle](#5-payment-status-lifecycle)
- [6. PaymentConnector SPI](#6-paymentconnector-spi)
- [7. Routing Engine](#7-routing-engine)
- [8. Non-functional Requirements](#8-non-functional-requirements)
- [9. Out of Scope (MVP)](#9-out-of-scope-mvp)

## 1. Product Summary

NexusChain MVP delivers a **self-hosted, open-source payment orchestration engine** that routes payments across multiple channels (blockchain + traditional PSPs) through a single unified API.

**One-liner**: One API to route payments across chains and PSPs, with full data sovereignty.

## 2. Target User (MVP)

Mid-size e-commerce / SaaS developers (team 5-20, monthly volume $10K-$1M) who need multi-channel payment acceptance without vendor lock-in.

## 3. MVP Feature List

| # | Feature | Priority | Module |
|---|---------|----------|--------|
| F1 | Unified Payment API (`POST /api/v1/payments`) | P0 | gateway |
| F2 | PaymentConnector SPI (pluggable channel adapters) | P0 | gateway |
| F3 | Routing Engine (rule-based: priority/weight/cost) | P0 | gateway |
| F4 | ChainConnector (NEX on-chain settlement via Core RPC) | P0 | gateway+core |
| F5 | MockConnector (sandbox testing) | P0 | gateway |
| F6 | HttpPspConnector (generic REST PSP adapter) | P1 | gateway |
| F7 | Merchant management + API Key auth | P0 (exists) | gateway |
| F8 | Webhook notifications (async, retry) | P0 (exists) | gateway |
| F9 | Payment status query + list | P0 | gateway |
| F10 | Connector health check + auto-failover | P1 | gateway |
| F11 | Explorer: blockchain explorer + payment orchestration dashboard (HMAC auth) | P1 | explorer |
| F12 | Multi-language SDK: PaymentClient (Java/JS/Python/Go) — **实际状态：四语言全部可用（Java 全能力 + JS/Py/Go 真实 RPC 契约实现，2026-09-01 v2.2.0 补真；查询直连 core，签名/提交走 wallet-service——架构决策）** | P1 | sdk |
| F13 | Cross-chain Bridge (lock/mint/burn/unlock) | Delivered | bridge |
| F14 | Settlement & Risk Engine | Delivered | settlement |
| F15 | Compliance (KYC/AML/DID) | Delivered | compliance |
| F16 | Analytics (Transaction Graph/BI) | Delivered | analytics |
| F17 | Price Oracle (Aggregated Feed) | Delivered | oracle |
| F18 | Consortium Connector (dual-chain routing) | Delivered | gateway |

## 4. Core API Definition

> **实现说明（API 路径差异）**：本节定义的编排 API `POST /api/v1/payments` 由
> `PaymentOrchestrationController` 提供，作为统一编排入口实际存在并可用。
> 与此同时，生产主链路采用订单模型 API `POST /api/v1/orders`（由
> `nexus-gateway` 的 `PaymentController` 提供，字段语义与编排 API 一致，
> 详见 `PaymentV2Controller` 注释）。两者关系：
> - `/api/v1/orders`：订单生命周期 API（创建→支付→确认→退款），为当前生产主接口；
> - `/api/v1/payments`：编排 API（含 connector/routing-rules 管理），面向编排场景。
> 下文示例沿用 PRD 原始定义的 `/api/v1/payments` 路径，实际对接请以
> `nexus-gateway/README.md` 的 API 概览为准。

### 4.1 Create Payment

```http
POST /api/v1/payments
Authorization: Bearer {api_key}
Content-Type: application/json

{
  "amount": 10000,
  "currency": "NEX",
  "description": "Order #12345",
  "metadata": { "order_id": "12345" },
  "routing": {
    "strategy": "priority",
    "preferred_connector": "chain"
  },
  "notify_url": "https://merchant.example.com/webhook"
}

Response 201:
{
  "id": "pay_abc123",
  "status": "PROCESSING",
  "amount": 10000,
  "currency": "NEX",
  "connector": "chain",
  "connector_payment_id": "0x...",
  "created_at": "2026-07-31T12:00:00Z",
  "expires_at": "2026-07-31T12:30:00Z"
}
```

### 4.2 Query Payment

```http
GET /api/v1/payments/{id}
Authorization: Bearer {api_key}

Response 200:
{
  "id": "pay_abc123",
  "status": "SUCCEEDED",
  "amount": 10000,
  "currency": "NEX",
  "connector": "chain",
  "connector_payment_id": "0x...",
  "chain_tx_hash": "abcdef...",
  "created_at": "...",
  "confirmed_at": "..."
}
```

### 4.3 List Payments

```http
GET /api/v1/payments?status=SUCCEEDED&limit=20&cursor=xxx
Authorization: Bearer {api_key}
```

### 4.4 Connector Management (Admin)

```text
GET    /api/v1/payments/connectors              - List registered connectors
POST   /api/v1/payments/connectors              - Register new connector config（待实现）
GET    /api/v1/payments/connectors/{id}/health  - Health check
DELETE /api/v1/payments/connectors/{id}         - Remove connector（待实现）
```

### 4.5 Routing Rules (Admin)

```text
GET    /api/v1/payments/routing-rules           - List rules
POST   /api/v1/payments/routing-rules           - Create rule
PUT    /api/v1/payments/routing-rules/{id}      - Update rule（待实现）
DELETE /api/v1/payments/routing-rules/{id}      - Delete rule
```

## 5. Payment Status Lifecycle

```text
CREATED → PROCESSING → SUCCEEDED
                    → FAILED
                    → EXPIRED
         → CANCELLED (merchant cancel before processing)
```

## 6. PaymentConnector SPI

```java
public interface PaymentConnector {
    String getId();
    String getType();  // "chain", "http_psp", "mock"
    String getDisplayName();
    boolean isActive();
    
    ConnectorPaymentResult createPayment(ConnectorPaymentRequest request);
    PaymentStatus queryPayment(String connectorPaymentId);
    ConnectorRefundResult refund(String connectorPaymentId, long amount);
    ConnectorHealth healthCheck();
    
    // 路由辅助（默认实现）
    default Set<String> supportedCurrencies() { return Set.of(); }
    default int feeBasisPoints() { return 0; }
}
```

## 7. Routing Engine

Strategies:
- **priority**: Try connectors in configured order, failover on error
- **weight**: Distribute by percentage (A/B testing)
- **cost**: Route to cheapest connector for given amount/currency
- **explicit**: Merchant specifies connector in request

Rule model:
```json
{
  "id": "rule_1",
  "name": "NEX payments go to chain",
  "conditions": { "currency": "NEX", "amount_gte": 0 },
  "strategy": "priority",
  "connectors": ["chain", "mock"],
  "priority": 10
}
```

## 8. Non-functional Requirements

- Latency: Payment creation < 500ms (excluding chain confirmation)
- Availability: Connector failover < 3s
- Idempotency: Same request_id returns same result
- Audit: All state transitions logged to audit trail
- Security: API Key + HMAC signature (existing)

## 9. Out of Scope (MVP)

- No-code workflow builder
- IoT device payments
- 300+ PSP connectors (only 2-3 to prove architecture)
- MPC multi-sig protocol (GG18/GG20) — Delivered (v2.0.0-rc1, 可信协调器模型)
- PoS consensus / L2 Rollup — Delivered (PoS 自 v1.2.3 / L2 自 v1.3.0 引入，v2.0.0-rc1 条件解冻)
