# 租户严格模式与旧退款 API 兼容开关口径（2026-12-30）

> 状态：**已定口径**（2026-12-30）
> 适用：`nexus-gateway`
> 决策人：用户
> 关联文件：`docs/product/scope.md`、`docs/runbooks/legacy-refund-migration.md`

## 1. 结论

当前两个默认值是**刻意保留的兼容开关**，不是缺陷，也不是安全缺口：

| 开关 | 当前口径 | 含义 |
|---|---|---|
| `nexus.tenant.require-api-key=false` | **保持 false**，直到租户建档 + 发钥 + 客户端/SDK 注入完成 | 这是**租户级隔离**开关，不是商户 API Key 鉴权开关；关闭只表示不强制 `X-Tenant-Api-Key`，不表示接口无鉴权 |
| `nexus.legacy-refund.enabled=true` | **保持 true**，直到旧退款链排空 + 客户端迁移完成 | 这是旧退款 API 的**弃用开关**，不是“是否允许退款”的资金开关；关闭只会让旧端点 410 |

因此，安全审计/评估不得把这两个默认值当成“缺鉴权/旧接口未关”的安全缺口；
它们是**兼容期开关**，只有在前置条件完成后才允许翻转。

## 2. 为什么现在不翻转

- `require-api-key=true` 会让所有未携带 `X-Tenant-Api-Key` 的 `/api/v1/**`、
  `/api/v2/**` 请求直接 401；当前还没有租户建档、发钥、SDK/客户端注入这条链路，
  直接翻转等于把存量调用打断。
- `legacy-refund.enabled=false` 会让旧退款端点直接 410；旧客户端是否已全部迁移、
  旧退款是否有未终态请求尚未确认，直接翻转等于把兼容面关闭。

## 3. 翻转前置条件

### `require-api-key=true`

只有同时满足以下条件才允许翻转：

1. 租户建档流程可用，且每个商户都能获得有效的 `X-Tenant-Api-Key`；
2. 客户端/SDK/交付文档明确要求携带该头；
3. 灰度验证证明新头不会造成 401 误伤；
4. 运维保留回滚开关 `NEX_TENANT_REQUIRE_API_KEY=false`。

### `legacy-refund.enabled=false`

只有同时满足以下条件才允许翻转：

1. 旧退款链已排空：`GET /api/v1/recovery-admin/legacy-refunds/summary`
   显示无未终态旧退款；
2. 存量客户端已切换到 `POST /api/v1/payments/{id}/refund`；
3. 按 `docs/runbooks/legacy-refund-migration.md` 完成显式迁移/关联与审计；
4. 运维保留回滚开关 `nexus.legacy-refund.enabled=true`。

## 4. 操作边界

- 这两个开关**不是安全门禁**；它们不会替代商户 API Key、请求签名、JWT/角色控制。
- 把它们当作“安全缺口”或“未修复项”上报时，必须先核对本文口径与前置条件。
- 工程侧不得在未完成前置条件时把默认值翻转；若未来需要翻转，应通过部署配置
  （例如 `NEX_TENANT_REQUIRE_API_KEY=true`、`nexus.legacy-refund.enabled=false`）完成，
  不应改仓库默认值来“顺带修复”。
- 若未来审计工具仍把这两项标为缺口，应在报告里注明“口径已定，等待前置条件完成”，
  而不是要求立即改默认值。
