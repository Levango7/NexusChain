# ADR-041：支付通道协作执行的链上前态证明（CHANNEL v3）

- **状态**：Accepted，精确父链与链尖防线本地实现完成，待独立复审与合入
- **日期**：2026-11-28
- **Owner**：ZCode
- **范围**：仅 `CHANNEL_OPEN / CHANNEL_UPDATE / CHANNEL_CLOSE` 的协作生命周期；不含单方争议、罚金、稳定币、桥、DID 或订阅

## 1. 独立激活

`nexus.payment.channel.activation-height` 默认 `Long.MAX_VALUE`，与 BATCH 的 `nexus.payment.extension.activation-height` 独立。代码合入不激活；BATCH 开关不得放行通道，通道开关也不得放行 BATCH 或其他扩展。

本 PR 同时修正 `AddressRule` 的地址版本字节（0x00→0x01）。这是区块有效性规则变更：所有节点必须使用同版本升级，混合版本会对含非 DEPOSIT 交易的区块产生接受/拒绝分歧，不能滚动混跑。

本补丁把 update/close 的 `to` 绑定到 `channelKey`，并把 previous/tip 限定在精确祖先链上，属于共识规则变更。它只能部署到**从未执行过通道交易**的网络（`activation-height` 为 `Long.MAX_VALUE` 或从未到达）。若某网络在旧格式（update/close 的 `to` 全零）下已产生已执行交易，新 tip 查询看不到这些旧交易，旧双签 payload 可能被重新包装成 close 造成二次结算；这种网络必须先生成并迁移链尖索引，或保持通道永久禁用，**换一个新的激活高度不足以修复**。部署前必须核对每个网络的通道激活配置与该链实际通道交易数。

## 2. 状态与链接

1. `CHANNEL_OPEN` 的交易哈希是 `channelId`。open 锁定 `tx.amount`，发送方支付该金额与实际手续费；参与方一获得全部通道余额，参与方二为零。
2. update/close 的 payload 必须包含 `channelId`、`previousTxHash` 和前态的规范编码 `previousState`，以及双方公钥、双方签名、递增 nonce 和新余额。update/close 的 `tx.to` 必须是 `channelId` 前 20 字节的索引键；open 的 `tx.to` 仍是对手方 pubkey hash。
3. 节点从上一笔链上交易导出后态，并与 payload 的 `previousState` 逐字节比对；状态比较本身为 O(1)。previous 交易与链尖查询目前按 `hash_prev_block` 逐块回溯，最坏为 O(祖先深度)，不读取内存/JDBC 当前通道状态作为共识依据。激活前必须用持久化链尖索引替代该扫描，或完成容量基准。
4. previous transaction 与当前通道链尖都必须来自精确 `parentHash` 的祖先链。链尖为 owner-independent 的 `channelKey` 最新 UPDATE/CLOSE；无链尖时只允许消费该分叉上的 CHANNEL_OPEN。旧前态、同块/跨块双消费和非本分叉交易一律拒绝。
5. 双方签名使用独立域分隔消息，覆盖 channelId、previousTxHash、nonce 与双方余额；公钥哈希必须匹配通道参与方。任何签名、前态、nonce、链接、负 fee 或高度冲突都拒绝整个执行。UPDATE 与 CLOSE 目前共用同一签名域：双方已签的最新状态可被任一参与方包成 CLOSE 提前结算，结算余额仍以双签为准，不构成资金损失；若未来为 CLOSE 增加争议期/锁定期，必须先给签名域加交易类型标签。
6. 同一通道的状态条目在区块内按顺序最后生效，再参与 V3 根；不同 `(kind,id)` 不得重复，BATCH 的交易哈希不得借此合并。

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

## 6. 本地验证证据

- nexus-core：2119 tests，0 failures，0 errors，37 skipped；SpotBugs/FindSecBugs `BugInstance=0`。
- 真实 H2 覆盖兄弟分叉链尖、父链外交易、未知区块/缺失祖先 fail-closed；StateDB 覆盖兄弟缓存分叉与 confirmed 边界；内核/账户/打包/重放覆盖旧前态、同块分支、跨块 stale、双 close、错误 channel key、负 fee、高度冲突、lookup 返回错哈希。
- 缓存父块账户物化已覆盖 0x10–0x15（CHANNEL/BATCH/稳定币）：`StateDB.applyTransaction` 只对**已通过 AccountRule/CompositeBlockRule 的区块**，按内核结果做等价的账户增量重放（sender 扣款、close 双方入账、批量收款、稳定币赎回返还）；物化器不验交易 tx signature、不查前态、不校验余额守恒，只在解析 channel payload 时做一次双签检查，不能作为 validator 使用。payload 解析按**内容交易哈希**缓存，并补 batch validate/地址/总额、channel 双签与 channelKey、稳定币收款/金额、close/redeem 手续费余额等廉价不变量。确定性重放失败返回不可用父状态（不缓存、不进入存储重试 outbox），祖先状态缺口抛专用 `CachedBlockReplayException`，真实 `DataAccessException`/`AccountStoreUnavailableException` 仍保留重试语义。`StateDBExtensionMaterializationTest` 以真实内核结果对照 close 与 mint→redeem 物化，并覆盖 batch 自付自收/重复收款、缺失账户、多级缓存、祖先缺口与 unsupported type。
- 重组写入前校验：`ReorgManager` 在 StateDB 写锁内（`executeUnderWriteLock`）完成收集→整链 `CompositeBlockRule` 校验→回滚→写入；任一校验失败则不回滚、不写入，存储异常向上重抛，部分写入失败回滚并终止；分叉点低于已确认水位时直接拒绝。同时修正分叉链收集漏掉紧邻分叉点区块、以及 `rollbackTo` 把未持久化 forkPoint 提升为 `latestConfirmed` 的问题。需要删除持久化状态行的 `StateRootMismatchHandler` 改用显式 `rollbackToAndRewindConfirmed`，只有该路径允许回卷确认水位。
- `AddressRule` 的地址版本字节由 0x00 修正为 0x01，与 `TransactionCheck`/`verifyAddress` 一致；此前 `CompositeBlockRule` 会拒绝所有非 DEPOSIT 交易，重组全量校验也无法通过正常分叉块。
- `StateRootMismatchHandler` 的 rollback 模式（默认 observe）使用 `rollbackToAndRewindConfirmed`；启用前须确认 target 不高于账户持久化高度（该模式依赖删除 target 以上的状态行），否则水位可能领先数据库。
- previous/tip 查询改为「索引候选 + 精确祖先校验」：候选按高度降序，与祖先链**同步单遍游标**（O(祖先步数+候选数)，不再每候选重启回溯）；无候选（首笔 update、未上链 mempool tx、无仓位）时 O(1) 查询返回，不再扫描到创世；>256 候选回退旧祖先扫描；未知块/缺失祖先 fail-closed；RDBMS 增加 50k header LRU，使工作集内的重复祖先查询命中内存（超出工作集的深回溯仍逐跳落库）。**残余激活阻断**：最老 tip 的首次回溯仍为 O(age)；缓存父块仍按账户重放——payload、参与方/收款人哈希已预计算（每账户 O(1) 查表，不再逐 item Base58/keccak），但仍是 O(账户数×交易数) 且在 StateDB 写锁内；缓存以内容交易哈希为 key，假定哈希覆盖字段（version/type/nonce/from/gasPrice/amount/signature/to/payload）在哈希后不被原地修改；height/blockHash 不参与哈希、允许执行期赋值（当前全部入口成立，`setHashCache` 仅用于重新计算 coinbase 哈希）。激活前必须补持久化链尖索引、整块单次物化或容量基准。
- 本 PR 只保证“未激活网络可安全合入”并移除缓存物化阻断；不宣称通道已可激活。
- 本 ADR 不提供生产激活、真实 L1、HA、真实资金、生产容量、长期 SLA 或法务结论。
