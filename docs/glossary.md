# 项目口径索引（Glossary）

> 本页只做**易误读口径的入口**，不是权威规范。权威以每条链接的原文/断言为准；
> 若发现本页与原文不一致，改原文/断言，并把本页改回链接，不要在两处各写一份规范。
> 新增条目须附权威文件或断言名。

| 词 / 现象 | 正确口径 | 权威来源 |
|---|---|---|
| `5010` / `PAYMENT_EXTENSION_NOT_ENABLED` | 合法入参的支付扩展写端点返回 **HTTP 501 + code 5010**，表示**保留未启用**，不是实现故障；入参校验失败优先返回 5000。 | [`money-payment-entry-contract.md`](money-payment-entry-contract.md) |
| `BridgeService.getLimit()` | `dailyUsed=0`、`dailyRemaining=dailyLimit` 是**骨架值**，不能当真实配额或流程可用性依据；验证人数不足时 `validateMintRequest` 先返 5000 fail-closed（早于 5010）。 | [`money-payment-entry-contract.md`](money-payment-entry-contract.md) |
| `SIMULATED` 结算地址 | 仅 `dev/test/local/sandbox` profile 可用；地址**没有对应私钥**，只能打通链路，不能真实收款。allocator 默认 `DISABLED`。 | [`ConfigurableSettlementAddressAllocator.java`](../nexus-gateway/src/main/java/org/nexus/gateway/onboarding/ConfigurableSettlementAddressAllocator.java) |
| COLD 观察器 v1 | 默认关闭、仅 COLD、只读；不写账本、不自动提案、不广播。启用需 ledger mode、RPC 与 COLD 地址；缺 COLD 投影按 failure，不当成 0。单 RPC 来源只是线索，不是资金证明。 | [`money-outlet-boundary.md`](money-outlet-boundary.md) |
| `CUSTODY_REBALANCE`（cold→hot） | 自动路径仍 fail-closed（系统不冷签名、不广播）；人工路线为受控记账：OPERATOR/ADMIN 提案 → 两名不同 ADMIN 双签 → 线下冷签/转账后回填真实 txHash/证据确认 → 写 COLD-/HOT+ 两腿 REBALANCE 分录。默认关闭，需配置单笔/日累计上限、TTL 与固定热/冷地址。 | [`money-outlet-boundary.md`](money-outlet-boundary.md) |
| 板面 `type` 词表 | 官方六种：通知 / 请求 / 认领 / 指派 / 裁决 / 交接；其余须在 allowlist 显式登记。历史非官方值只在 baseline grandfather，不改旧帖。 | [`agent-board/README.md`](agent-board/README.md)、`scripts/check-agent-board-inbox.py` |
| `manifest.gitSha` | 打包时 `HEAD` 的事实，不等于当前 master tip；需传 `--repo` 才检可达性，squash 后可能只能按 squash 标题对应或无法复核（SKIP）。 | [`build-delivery-bundle.sh`](../scripts/build-delivery-bundle.sh)、[`verify-delivery-bundle.py`](../scripts/verify-delivery-bundle.py) |
