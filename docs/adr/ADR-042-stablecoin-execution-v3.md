# ADR-042：稳定币抵押仓位的确定性执行（MINT / REDEEM）

- **状态**：Accepted，实现与本地验证完成
- **日期**：2026-11-29
- **Owner**：ZCode
- **范围**：仅 `MINT_STABLECOIN` 与 `REDEEM_STABLECOIN`；不含预言机更新、清算、桥、DID 或订阅

## 1. 独立激活与仓位

`nexus.payment.stablecoin.activation-height` 默认 `Long.MAX_VALUE`，与 BATCH、CHANNEL 及其他扩展独立。仓位 ID 为 `pos-<initialMintTxHash>`，每个地址可有多个独立仓位；不得使用固定 `pos-<owner>`，否则省略前态的初始 MINT 可能覆盖旧仓位并抹去债务。仓位状态进入 `PaymentStateEntry.Kind.POSITION`，不得用链下 store 作为共识真值。

## 2. 前态证明

1. 首次 MINT 不需要前态，其仓位 ID 由该交易哈希唯一派生，`to` 为 20 字节零值；后续 MINT/REDEEM 必须携带匹配的 `positionId`、`previousTxHash` 与 140 个小写十六进制字符的 `previousState` 规范编码。
2. 后续交易的 `to` 为初始 MINT 哈希前 20 字节（positionKey），用于现有交易索引查询；完整 32 字节哈希仍由 payload 的 positionId 与链上交易证明约束，索引前缀只负责定位。
3. 节点从上一笔 MINT/REDEEM 导出后态并逐字节比对，不递归遍历仓位历史；同时必须在当前区块已执行链尖或精确父区块索引中确认 `previousTxHash` 仍是该 owner + positionKey 的最新链尖。无后续交易时只允许消费初始 MINT，旧前态与同块/跨块双消费一律拒绝。
4. 父链查询由当前块 O(1) 链尖、有限未确认块缓存和数据库索引共同完成；持久化段以 parentHash 为锚点沿 `hash_prev_block` 逐块迭代，且高度严格下降保证有界。禁止用全局哈希读取或 `is_canonical`/全局高度排序代替祖先关系，不得以 PaymentStateStore 的易失缓存替代共识链尖。持久化祖先扫描的最坏成本随链高线性增长，生产激活前必须补容量基准或持久化链尖索引。
5. `previousState` 包含所有者、抵押量、已铸量、抵押率、清算价、状态和创建/更新高度。金额、状态、链接或负 fee 非法均拒绝整个执行；RPC/P2P 未携带的高度 0 由当前区块高度固定，非零高度若与执行高度冲突则拒绝，确保后续重放使用同一高度。
6. 已关闭仓位不可重开或继续赎回，也不能通过引用关闭前的健康前态复活；新的抵押仓必须由新的初始 MINT 创建，避免覆盖任何既有仓位。

## 3. 资金守恒

1. MINT：`sender -= collateral + fee`，仓位增加 collateral 与 minted；抵押率必须至少 150%，清算价按既有公式精确向下取整。
2. REDEEM：`returned = floor(previousCollateral × redeemAmount / previousMintedAmount)`；`feePayer -= fee` 后返还 returned，仓位同步减少 collateral 与 minted。
3. 全额赎回返还全部抵押并关闭仓位；部分赎回重算抵押率与清算价。自付费用与自身返还必须在同一账户副本上原子结算。
4. 所有金额使用精确整数与 BigDecimal DOWN，禁止 double、溢出或部分写入。
5. 出块时先通过重放取得 executedFee，使用 Math.addExact 将其计入 coinbase，重算 coinbase 哈希并再次执行最终重放；更新 hashCache 时必须同时使 hashHexString 缓存失效。交易 Merkle 根与 V3 状态根必须全部由最终金额和最终交易集合产生，禁止在根最终化后补记手续费。

## 4. 边界

- 预言机价格、WARNING/LIQUIDATABLE、清算及罚金需独立 ADR 和状态机。
- `StableCoinPosition` 现有模型只作领域参考；`PaymentStateStore` 如保留只能做索引或展示缓存。
- 本 ADR 不提供生产激活、真实 L1、HA、真实资金、生产容量、长期 SLA 或法务结论。

## 5. 本地验证证据

- nexus-core：2085 tests，0 failures，0 errors，37 skipped；SpotBugs/FindSecBugs `BugInstance=0`。
- 真实 H2 行覆盖同高兄弟分叉、父链外交易、最近重复交易高度与块内 tx_index；父链外 initial 另由全局可读但父链不可读的 Mock 场景拒绝。内核、账户校验、打包、重放和 PoW/PoS 出块均覆盖旧前态双消费与最终 coinbase 双根。
- 独立 reviewer/security 复审已分别关闭旧前态双消费、跨分叉状态导入、重组重复过滤、coinbase 最终化和旧 hashHexString 缓存问题。
- 代码卫生与打包一致性通过；上述均为本地证据，合并前仍须通过完整 PR 与 post-merge 门禁。
