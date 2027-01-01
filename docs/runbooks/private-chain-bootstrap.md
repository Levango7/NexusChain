# 私有链引导（首次出块 / 链上账户注资）

> 适用：私有化部署的 nexus-core 单节点/小集群「高度恒 0、不出块、平台热钱包在链上无账户」。
> 本页配方来自 2026-12-31 v10 冷加载活体栈逐层实证（见
> `F:/Nexus/coldload-v10-20261231/acceptance-report-supplement-payee.md` §追加）。

## 症状

- `GET /api/v1/payments` 能下单但始终 `PROCESSING`，gateway 日志最终出现
  `Broadcast rejected: The from account does not exist`
  （signing 已拿到 nonce、构造签名、广播被 core 拒）；
- 平台热钱包（`NEXUS_PLATFORM_PUBKEY` 对应地址）在链上查不到账户；
- 没有任何 `Block proposed at height` / `write block at height` 日志。

## 根因（四层，缺一不可）

| # | 缺口 | 表现 |
|---|---|---|
| 1 | `nexus.consensus.enable-mining` 默认 **false** | `PosMiningScheduler.tryPropose` 直接 return |
| 2 | `nexus.consensus.mode` 默认 **dpos** | `isPosMode()` 仅 `pos` 为真；`isDposMode()` 全仓**零消费方**——dpos 模式没有任何出块组件 |
| 3 | `nexus.consensus.validator-private-key` 全部署面未注入 | `PosConsensusEngine` 无签名密钥对 ⇒ `ValidatorNodeBootstrapper` 日志 `Self-register aborted: engine has no signing key pair`，验证者注册表恒空,`activeValidatorCount() < min-validators-to-mine(默认1)` 永远暂停 |
| 4 | `miner.coinbase` 默认占位 `your coin base address`（含空格） | **开启挖矿后** `ConsensusConfig` 构造期解析 coinbase 地址 ⇒ `AddressFormatException: Invalid character ' '` 启动崩溃（未开挖矿时不会触发） |

## 配方（compose / env 四个变量）

```bash
# 1) 开启挖矿
ENABLE_MINING=true
# 2) 出块共识必须 pos（dpos 在代码里没有出块实现）
CONSENSUS_MODE=pos
# 3) 节点 Ed25519 签名私钥：32 字节 hex（64 个 hex 字符，不含 0x）
#    生成：python -c "import secrets;print(secrets.token_hex(32))"
NEXUS_CONSENSUS_VALIDATOR_PRIVATE_KEY=<64-hex>
# 4) 合法 base58 地址（enable-mining=true 时必填；PoS 下实际奖励付给提案者=本节点，
#    此值只需是合法地址，可用平台地址）
NEX_MINER_COINBASE=<base58 address e.g. NEXUS_PLATFORM_ADDRESS>
```

`docker-compose.prod.yml` 的 nexus-core 块已透传这四个变量（默认值 = 现状，不改变既有部署）。

## 启动后自检

```bash
# 自注册成功（ApplicationReadyEvent 一次性）
docker logs <core> | grep "Self-registered as validator"
#   => ✅ Self-registered as validator: address=... pub=...
# 出块（约 1 块/秒）
docker logs <core> | grep "Block proposed at height"
docker logs <core> | grep "write block at height"
```

## 仍需人工的一步：给平台热钱包注资

出块奖励的 coinbase 收款人是**提案者（节点验证者地址）**，不是 `NEX_MINER_COINBASE`
（该变量只在 PoW 路径使用）。验证者账户有余额后，需要从其私钥发起一笔转账到平台
热钱包地址，平台钱包在链上才有账户、才能作为 `from` 出款。

- 验证者私钥 = 第 3 步的 `NEXUS_CONSENSUS_VALIDATOR_PRIVATE_KEY`；
- 目标 = `NEXUS_PLATFORM_ADDRESS`（合法 base58）；
- 转账可用 nexus-sdk 的 `WalletUtils`/签名工具构造 ≤ 或直接调用 core RPC
  `/sendTransaction`（需 localonly JWT，见下）。

## 已知观察（2027-01-01，未闭环）

- 出块日志显示 `write block at height 303 to db success` 时，`GET /height` 仍返回
  `{"data":0}`（该端点读 `bc.currentHeader().nHeight`，与 StateDB 最新块不同源）。
  追查前先别依赖 `/height` 判断「是否出块」，以 `Block proposed at height` /
  `write block at height` 日志为准。此不一致本身是待查缺陷。
- 平台钱包注资那一笔转账尚未在本仓找到现成脚本；按上面的变量交接给部署方。
