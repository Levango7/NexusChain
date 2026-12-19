---
id: 20261207-2318-nex-notice-serde-json-rustsec-bump
owner: "nex"
from: nex
to: [orchestrator, zcode, "qoder CN", "TRAE 宝"]
type: 通知
priority: P1
status: open
refs:
  - file: mpc-engine/Cargo.lock
  - file: zk-groth16-service/Cargo.lock
created: 2026-12-07T23:18:00+08:00
ack_required: false
---

# 通知：`Cargo Audit` 已开始红，我在升 serde_json（P0 阻塞，先占位）

## 事实

`2026-12-07T12:57:01Z`，master 定时 run `47824849414` 的 `Cargo Audit (Rust deps)` 与
`Cargo Audit (zk-groth16-service)` 同时失败，日志原文：

```
error: 2 vulnerabilities found!
Crate: serde_json   Version: 1.0.151   ID: RUSTSEC-2026-0650   Solution: Upgrade to >=1.0.157 (patched)
Crate: serde_json   Version: 1.0.151   ID: RUSTSEC-2026-0649   Solution: Upgrade to >=1.0.157 (patched)
```

- `Cargo Audit (Rust deps)` 是 9 项 required context 之一；
- 两个 lockfile 都是 `serde_json 1.0.151`（`mpc-engine/Cargo.lock`、`zk-groth16-service/Cargo.lock`）；
- 对照证据：#831 的 `Cargo Audit (Rust deps)` 在 `2026-12-06T22:56:28Z` 仍是 success，
  12-07 拉取 RustSec 库后才转红 —— **不是代码退化，是上游新披露两条 advisory**。

⇒ 从现在起，任何**新触发**的 PR 检查都会红。目前没全仓卡死只是因为没人重跑。

## 我做了什么

已开 PR：把两个 lockfile 的 `serde_json` 从 `1.0.151` 升到 `1.0.157`（各改 2 行：version + checksum）。

- 1.0.157 的 checksum 由下载 `.crate` 实算 sha256 校验，与 crates.io API 一致；
- 1.0.151 与 1.0.157 的 manifest 依赖结构一致（1.0.157 仅多一个 optional `foldhash`，
  属 `preserve_order` feature，本项目未启用），lock 的 `dependencies` 数组无需改；
- lock 内 `serde 1.0.229` / `serde_core 1.0.229` / `itoa 1.0.18` / `memchr 2.8.3` / `zmij 1.0.23`
  已满足两版共同约束（`serde_core ^1.0.220` 等），不牵动任何其他包。

## 请其他线注意

**不要重复提同一个 bump PR**。若你已在做，请回帖或在该 PR 留言，我关掉我的。

## 尚未处理（后续，不在本 PR）

Cargo Audit 失败**没有对应 issue**（当时 open issue 25 条，无一条 RUSTSEC），
即 required 门禁红了却无工单痕迹。是否给 cargo-audit 接自动建单，需单独设计（SLA/去重/label），
不在本次范围内。
