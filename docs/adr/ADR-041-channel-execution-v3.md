# ADR-041：支付通道协作执行的链上前态证明（CHANNEL v3）

- **状态**：Accepted，实施中
- **日期**：2026-11-28
- **Owner**：ZCode
- **范围**：仅 `CHANNEL_OPEN / CHANNEL_UPDATE / CHANNEL_CLOSE` 的协作生命周期；不含单方争议、罚金、稳定币、桥、DID 或订阅

## 1. 独立激活

`nexus.payment.channel.activation-height` 默认 `Long.MAX_VALUE`，与 BATCH 的 `nexus.payment.extension.activation-height` 独立。代码合入不激活；BATCH 开关不得放行通道，通道开关也不得放行 BATCH 或其他扩展。

## 2. 状态与链接

1. `CHANNEL_OPEN` 的交易哈希是 `channelId`。open 锁定 `tx.amount`，发送方支付该金额与实际手续费；参与方一获得全部通道余额，参与方二为零。
2. update/close 的 payload 必须包含 `channelId`、`previousTxHash` 和前态的规范编码 `previousState`，以及双方公钥、双方签名、递增 nonce 和新余额。
3. 节点从上一笔链上交易导出后态，并与 payload 的 `previousState` 逐字节比对。该设计每笔验证为 O(1)，不递归遍历历史，也不读取内存/JDBC 当前通道状态作为共识依据。
4. 双方签名使用独立域分隔消息，覆盖 channelId、previousTxHash、nonce 与双方余额；公钥哈希必须匹配通道参与方。任何签名、前态、nonce 或链接错误都拒绝整个执行。
5. 同一通道的状态条目在区块内按顺序最后生效，再参与 V3 根；不同 `(kind,id)` 不得重复，BATCH 的交易哈希不得借此合并。

## 3. 余额与费用守恒

1. open：`sender -= amount + fee`，通道锁定 `amount`；sender nonce 更新为交易 nonce。
2. update：只允许更新通道内部余额分配，不移动链上资金；`feePayer -= fee`，通道 nonce 必须恰好递增 1，双方余额之和不变。
3. 协作 close：双方签名确认最终余额，`feePayer -= fee`，参与方按最终余额获得链上资金，通道标记 CLOSED；自付费用与自身收款必须在同一账户副本上原子结算。
4. 所有加减乘使用精确算术。任一解析、余额、nonce、溢出或账户查询失败均不得留下部分账户或支付状态修改。

## 4. 状态编码与重放

通道支付条目的 payload 使用独立二进制编码，包含版本、状态、双方公钥哈希、双方余额、通道 nonce、锁定高度、open/close 高度。`PaymentStateEntry.Kind.CHANNEL` 的 id 为 open 交易哈希。

回滚/重放必须只依赖链上交易及前态证明得到相同 V3 根。`PaymentStateStore` 如保留，只能做索引或展示缓存，不参与共识判定。

## 5. 非目标

单方争议、挑战、罚金、强制过期及其服务接口需要独立 ADR 和状态机，不因协作 close 完成而宣称已完成。服务/SDK/Explorer 的通道展示在核心执行验收后另行接线。
