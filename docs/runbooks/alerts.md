# PrometheusRule 告警

## 设计原则

- 起步 **4 条** critical/warning（设计稿 PLAN-002 §3.2）；2026-09-07 起 5 条、
  2026-09-09 起 11 条、2026-10-26 起 15 条 + PLAN-045 最终性 2 条 +
  PLAN-052 弃权 1 条 = 18 条；2026-11-04 起 24 条（PLAN-066 拒绝计数 +2、
  PLAN-073 最终性 outbox +4）；2026-11-09 起 **25 条**（20261105-0003 裁决⑤
  调账日上限观测 +1；单一真源 = `deploy/k8s/50-prometheus-rules.yaml`）
- 以 `kube_*` 通用 metrics 为主；`nexuschain_block_height` / `jvm_*` /
  `container_*` 等已确认真实注册或集群开箱即有的指标为辅——**规则只允许引用
  真实存在的指标**（2026-09-09 整合时退役了 11 条引用幽灵指标名的 legacy 告警）
- `for:` 必填——避免抖动误报（链停/资源类 5-10min；在线类 1min）
- 告警标签统一（severity + component + service）

## 25 条告警（2026-09-07 +1 链停告警；2026-09-09 告警真值整合 +6；2026-10-18 批次③ runbook 补全；2026-10-26 PLAN-040 区块持久化 +4；2026-10-27 PLAN-045 最终性 +2、PLAN-052 弃权风险 +1；2026-11-02 PLAN-066 拒绝计数 +2；2026-11-04 PLAN-073 最终性 outbox +4；2026-11-09 0003 裁决⑤ 调账日上限观测 +1）

| 名称 | 级别 | 触发条件 | 含义 |
|---|---|---|---|
| BlockchainCoreStalled | critical | `max(nexuschain_block_height)` 5min 无增长 | 链停摆（精确信号） |
| MpcEngineCrashLooping | critical | mpc-engine 容器 CrashLoopBackOff ≥ 5min | 签名服务停摆 |
| MpcEngineNotReady | warning | mpc-engine Pod 至少 1 个非 Ready ≥ 5min | 安全冗余损失 |
| MpcEngineResourceUnbound | critical | PVC 未绑定 或 mpc-engine Pod 非 Running ≥ 5min | 存储或调度故障 |
| NexusServiceUnhealthy | warning | Java 编排服务不可用副本 > 50% 持续 5min | 任何 Java 服务降级 |
| JvmGcTimeHigh | warning | GC 时间/运行时间 > 20% 持续 5min | 内存压力 / Full GC 前兆 |
| JvmHeapUsageHigh | warning | 堆使用/堆上限 > 85% 持续 5min | OOM 风险 |
| PodCpuUsageHigh | warning | 容器 CPU / limit > 80% 持续 10min | CPU 节流影响延迟 |
| PodMemoryUsageHigh | warning | working_set / limit > 90% 持续 10min | OOMKilled 风险 |
| ServiceDown | critical | Prometheus `up` 抓取失败持续 1min | 服务不可达（最基础信号） |
| SeataTcDown | critical | Seata TC 抓取失败持续 1min | 分布式事务协调停摆 |
| BlockWriteFailuresDetected | warning | `increase(nexus_block_writer_write_failures_total[10m]) > 0` 持续 5min | 有写库失败/跳块尝试（尝试次数，可被后续补写） |
| BlockWriterStateUpdateTimeouts | critical | `increase(nexus_block_writer_state_update_timeouts_total[10m]) > 0` 持续 5min | `pendingBlock` 状态更新等待超时被强制清空 |
| BlockPersistenceBacklog | warning | `memory_pending > 0 or database_pending > 0` 持续 10min | 内存队列/持久化 outbox 持续积压 |
| BlockOutboxUnreadable | warning | `nexus_block_outbox_readable == 0` 持续 5min | outbox 已装配但读不到数据库 |
| FinalityStalled | critical | `changes(nexus_finality_latest_voted_epoch[15m]) == 0` 持续 10min | 最终性水位 15min 无增长（最终化停滞） |
| FinalityBelowQuorum | warning | `nexus_finality_progress_percent < 100` 持续 10min | 最终性进度不足（票没收齐） |
| BlockAdoptionAbstainRisk | warning | `nexus_finality_abstain_risk == 1` 持续 5m | 区块采纳出现 unknown-proposer 弃权风险（单节点、原因维度） |
| FinalityVoteRejected | warning | `increase(nexus_finality_vote_rejected_total{reason=~"signature_invalid\|pubkey_mismatch\|checkpoint_hash_invalid\|checkpoint_limit_exceeded\|payload_too_large"}[10m]) > 0` 持续 5min | 最终性投票出现异常拒绝（伪造/畸形/超限） |
| FinalityFinalizeRejected | critical | `increase(nexus_finality_finalize_rejected_total[15m]) > 0` 持续 10min | 最终化因聚合验签失败被拒 |
| FinalityOutboxDropping | warning | `increase(nexus_finality_outbox_dropped_total[10m]) > 0` 持续 1min | 内存补写队列满，票被**永久丢弃** |
| FinalityOutboxBacklog | warning | `nexus_finality_outbox_database_pending > 0` 持续 10min | 持久化 outbox 持续积压 |
| FinalityOutboxMemoryBacklog | warning | `nexus_finality_outbox_pending > 0` 持续 10min | 内存补写队列持续积压（不依赖 DB 可读） |
| FinalityOutboxUnreadable | warning | `nexus_finality_outbox_database_readable == 0` 持续 5min | outbox 已装配但读不到数据库 |
| ReconciliationAdjustmentOverLimit | warning | `increase(nexus_reconciliation_adjustment_over_limit_total[10m]) > 0` 持续 5min | 自动调账命中日上限（enforce=false 观测期的先行信号） |

后 6 条的排障手册见下方“新增 6 条告警排障手册”章节（2026-10-18 批次③ 补全）。

**BlockchainCoreStalled 说明（2026-09-07 应用 metrics 落地）**：
- 数据链路：`CoreMetricsConfig`（nexus-core）注册 `nexuschain_block_height`
  gauge（lazy 读 `stateDB.getBestBlock().nHeight`）→ `/actuator/prometheus`
  （actuator + micrometer-registry-prometheus，同 19585 端口）→ nexus-core
  ServiceMonitor（deploy/helm/charts/nexus-core/templates/servicemonitor.yaml，
  抓 headless Service rpc 端口）→ Prometheus
- 与 MpcEngineCrashLooping **互补保留**：链停可能是 mpc-engine 挂（CrashLoop
  覆盖）也可能是共识/存储问题（块高覆盖后者的盲区）
- **dev/staging 噪音警告**：genesis 刚起或单节点 dev 块高不增长是预期——
  仅 prod（多节点 + ENABLE_MINING=true）视为停摆；其他环境按
  Alertmanager 路由静默

## 新增 6 条告警排障手册（2026-09-09 整合入规则 · 2026-10-18 批次③ 补全 runbook）

### JvmGcTimeHigh（warning · component=jvm）

- **触发**：`rate(jvm_gc_pause_seconds_sum[5m]) / clamp_min(rate(process_uptime_seconds[5m]), 1) > 0.20`（按 service/instance）
- **含义**：GC 时间占运行时间 > 20%——内存压力或频繁 Full GC 的前兆，先于 OOM 出现
- **排查**：
  ```bash
  kubectl -n nexus top pod
  # 容器内取 actuator 指标（distroless 镜像自带 /busybox wget；端口按服务：
  # gateway:8080 / signing:8082 / wallet:8083 / bridge:8084 / api-gateway:8085）
  kubectl -n nexus exec <pod> -- /busybox wget -qO- \
    http://localhost:8080/actuator/metrics/jvm.gc.pause
  ```
- **处置**：伴随 `JvmHeapUsageHigh` 时按该条处置（扩容/查泄漏）；仅 GC 高而堆平稳 → 查分配速率（批量任务/流量突增/回放）
- **注意**：指标需服务暴露 `/actuator/prometheus` 且 ServiceMonitor 抓取在线；`service` 标签为 K8s Service 名（nexus-*）

### JvmHeapUsageHigh（warning · component=jvm）

- **触发**：`sum(jvm_memory_used_bytes{area="heap"}) / sum(jvm_memory_max_bytes{area="heap"}) > 0.85` 持续 5min
- **含义**：堆逼近上限——继续增长将 Full GC 频繁、最终 OOMKilled（容器视角联动 `PodMemoryUsageHigh`）
- **排查**：
  ```bash
  kubectl -n nexus exec <pod> -- /busybox wget -qO- \
    http://localhost:8080/actuator/metrics/jvm.memory.used
  kubectl -n nexus describe pod <pod> | grep -A5 "Last State"   # 是否已有 OOMKilled 历史
  ```
- **处置**：短期扩容 memory limit（helm: `deploy/helm/charts/nexus-*/values.yaml` 的 `resources.limits.memory`；静态清单/compose 同步同口径——2026-10-18 批次③ 起三路径均已显式限定）；中长期查泄漏（对象滞留/无界缓存）
- **注意**：堆上限 `jvm_memory_max_bytes` 与容器 memory limit 联动（JDK17 容器感知默认取 limit 的 1/4）

### PodCpuUsageHigh（warning · component=resource）

- **触发**：`sum(rate(container_cpu_usage_seconds_total[5m])) / kube_pod_container_resource_limits{resource="cpu"} > 0.80` 持续 10min
- **含义**：逼近 CPU limit → CFS 节流（throttling）→ 请求延迟上升（尤其 MPC 仪式/桥接批处理路径）
- **排查**：
  ```bash
  kubectl -n nexus top pod
  kubectl -n nexus get pod <pod> -o jsonpath='{.spec.containers[*].resources.limits.cpu}'
  # 节流证据（PromQL）：rate(container_cpu_cfs_throttled_periods_total{namespace="nexus"}[5m])
  #                    / rate(container_cpu_cfs_periods_total{namespace="nexus"}[5m]) > 0.25
  ```
- **处置**：确认非死循环后调高 CPU limit / 启用 HPA（helm values HPA 段；HPA 启用时 `replicaCount` 作为初始值）；mpc-engine 高 CPU 属仪式期正常负载

### PodMemoryUsageHigh（warning · component=resource）

- **触发**：`container_memory_working_set_bytes / kube_pod_container_resource_limits{resource="memory"} > 0.90` 持续 10min
- **含义**：working_set 逼近 limit——OOMKilled 风险（working_set 比 JVM 堆更接近内核判定口径）
- **排查**：
  ```bash
  kubectl -n nexus top pod
  kubectl -n nexus describe pod <pod> | grep -B2 -A6 "OOMKilled"   # 重启历史
  # mpc-engine（Rust）额外查会话落盘量：MPC_ENGINE_SESSION_DIR
  # 2026-11-02 起运行阶段是 distroless（无 shell / 无 du），镜像内只注入了
  # 静态 busybox，改用 /busybox du（去掉 2026-11-02 前的 `du -sh ...` 写法）。
  kubectl -n nexus exec mpc-engine-0 -- /busybox du -sh /app/data/sessions
  ```
- **处置**：扩容 memory limit；Rust 引擎清理历史会话数据；Java 服务联动 `JvmHeapUsageHigh` 处置

### ServiceDown（critical · component=service）

- **触发**：`up{job=~"nexus-.*", namespace="nexus"} == 0` 持续 1min（本组最灵敏的一条）
- **含义**：Prometheus 抓取目标不可达——Pod 崩溃 / 端口漂移 / NetworkPolicy 阻断 / ServiceMonitor 配置漂移
- **排查**：
  ```bash
  kubectl -n nexus get pod | grep <job 去掉 nexus- 前缀>
  kubectl -n nexus get servicemonitor
  kubectl -n nexus get endpoints <service>
  # Prometheus UI → Status → Targets → 找到对应 job 看最近错误
  ```
- **处置**：恢复 Pod（`kubectl describe` / `logs`）；目标失踪时查 ServiceMonitor 的 endpoint/port 与 Service 端口名对齐

### SeataTcDown（critical · component=seata）

- **触发**：`up{job="seata-tc", namespace="nexus"} == 0` 持续 1min
- **含义**：Seata TC 不可达——分布式事务无法提交/回滚，支付与桥操作可能挂起（gateway/wallet/signing 的全局事务路径）
- **排查**：
  ```bash
  kubectl -n nexus get pod | grep seata
  kubectl -n nexus logs <seata-pod> --tail=200
  kubectl -n nexus exec <seata-pod> -- bash -c 'echo > /dev/tcp/127.0.0.1/8091 && echo TC-LISTEN-OK'
  ```
- **重要前提（2026-09-10 实测修正）**：仅当集群存在 `job="seata-tc"` 抓取目标时本条才有数据；无目标时 `up` 序列缺失、表达式无数据、不触发（原 `absent()` 分支会恒为 1 造成永久假告警，已移除）。部署时需为 Seata 配置对应抓取，否则本条为“已定义未生效”状态。
- **处置**：优先恢复 TC；查 nacos 注册状态（`deploy/k8s/31-seata.yml`）与 DB 连接（按 seata 存储模式）

## 区块持久化 4 条告警排障手册（PLAN-040 · 2026-10-26）

指标由 `org.nexus.metrics.BlockPersistenceMetrics` 注册（nexus-core，
`/actuator/prometheus`）。**写失败/超时是纯内存读；outbox 行数/年龄/重试次数
是应用内 30s 采样**——Prometheus 抓取本身不查库，PG 抖动不会把整页抓取拖超时。

### BlockWriteFailuresDetected（warning · component=blockchain-core）

- **触发**：`increase(nexus_block_writer_write_failures_total[10m]) > 0` 持续 5min
- **含义**：`StateDB.writeBlock` 写入失败/跳块。**计数口径是"尝试次数"**：
  同一高度在后续确认轮次重试会重复计数（PLAN-039 测试床 2 分钟 1666 次约对应
  50 个高度区间）；单次失败可能已被补写，不等于链停摆。
- **排查**：
  ```bash
  curl -s http://<core-pod>:19585/consensus/block-writer   # writeFailures / lastFailureHeight / lastFailureAtMillis
  curl -s http://<core-pod>:19585/consensus/block-outbox    # 结合积压看
  kubectl -n nexus logs <core-pod> --tail=200 | grep -i "failed to write block"
  ```
- **处置**：若 `writeFailures` 停止增长且 `lastFailureHeight` 已被后续高度越过 ⇒
  已自愈，记录即可；持续增长 ⇒ 查 PG（连接/磁盘/锁）与 `BlockPersistenceBacklog`。
- **注意**：`writeFailures=0` 不代表没有整库停机——停机走内存重试队列
  （`PendingBlocksManager`），看 `nexus_block_outbox_memory_pending`。

### BlockWriterStateUpdateTimeouts（critical · component=blockchain-core）

- **触发**：`increase(nexus_block_writer_state_update_timeouts_total[10m]) > 0` 持续 5min
- **含义**：`writeBlock` 等待账户状态更新超时，`pendingBlock` 被**强制清空防死锁**。
  可能让后续区块采纳卡住，属高优先级信号。
- **排查**：同 `GET /consensus/block-writer`；日志 grep `state update timeout`；
  查 PG 长事务/锁等待（`pg_stat_activity`）与连接池耗尽。
- **处置**：解除 PG 阻塞后观察计数停止；若持续，保留现场（线程栈 + PG 锁图）
  再重启，不要只重启了事。

### BlockPersistenceBacklog（warning · component=blockchain-core）

- **触发**：`nexus_block_outbox_memory_pending > 0 or nexus_block_outbox_database_pending > 0` 持续 10min
- **含义**：正常排空是秒级；持续 10 分钟仍有积压 ⇒ PG 写入慢/不可用，或补写循环无进展。
  - `memory_pending`：整库停机后的内存重试队列（上限 100，PLAN-039 实测 0→100）；
  - `database_pending`：持久化 outbox 待补写行（跨重启）。
- **排查**：
  ```bash
  curl -s http://<core-pod>:19585/consensus/block-outbox
  # oldestPendingCreatedAt 换算年龄；maxAttempts 看单行重试次数
  ```
- **处置**：先恢复 PG；恢复后确认 `database_pending` 归零、`oldest_pending_age_seconds`
  回落。**不要手工删除 outbox 行**——它是恢复数据/审计证据（PLAN-039 §2.3）。
  年龄持续增长且 `maxAttempts` 很高 ⇒ 可能有恒失败行，保留现场并按 PLAN-039
  的 revisit 条件评估。

### BlockOutboxUnreadable（warning · component=blockchain-core）

- **触发**：`nexus_block_outbox_readable == 0` 持续 5min
- **含义**：outbox 已装配但连续读不到数据库（`databasePending=-1`）。此时链可能仍
  在内存中出块，但补写/重启恢复能力受限；`database_pending` 等指标为 NaN（不是 0）。
- **排查**：`curl /consensus/block-outbox` 看 `enabled=true` + `databasePending=-1`；
  查 PG 可达性、DBCP2 连接池、网络策略。
- **处置**：优先恢复 PG；恢复后 `readable` 回 1、`databasePending` 归零。
  若 `enabled=false`（未装配 outbox），本条不触发——那是配置选择，不是故障。

## 最终性 2 条告警排障手册（PLAN-045 · 2026-10-27）

指标由 `org.nexus.metrics.FinalityMetrics` 注册（nexus-core），数据源与
`GET /consensus/finality`（PLAN-044）**同一份只读内存快照**：链头走
`ChainHeadProvider`（内存，不查库），最终性视图走 `FinalityGadget` 内存聚合。
非 pos 模式（未装配最终性共识）时指标缺失（无序列）——表达式不成立，不会误报。

**为什么不用"单次采样 percent < 100%"做告警**：`progress_percent` 是**提交时
快照**，2 验证人拓扑下刚投完自己通常 50%、收到对端票后翻 100%
（PLAN-043/044 实测的顺序浮动）。单点采样必误报，所以两条规则都用**持续量**：
水位是否在动（`changes`）与 10 分钟窗口的 percent。

**PLAN-047 重标定的两个关键点（勿凭直觉改阈值）**：
1. 健康 3 验证人拓扑的 `finalityLag` 基线**恒为 2**（轮转 + 视图切换使投票稳定
   落后链头 2 个 epoch）——旧的 `lag>=2` 会持续误报 critical，阈值已废弃；
2. 最终性真死锁时，按"回溯窗内取最近有票 epoch"定义的 lag 会变 **NaN ⇒ 告警
   熄火**（最该响的时候哑了）。现在 `latest_voted_epoch` 是**粘滞水位**
   （有记录才前进、没记录保持），死锁时水位冻结、`finalityLag` 无界增长、
   `progress` 冻结在最后已知值——两个特征都可告警。

### FinalityStalled（critical · component=blockchain-core）

- **触发**：`changes(nexus_finality_latest_voted_epoch[15m]) == 0` 持续 10min
- **含义**：最终性**水位** 15 分钟没有增长——投票/收敛已停（健康时约每 epoch
  推进；2 块/epoch×3s ≈ 6s 一次）。这是"出块正常但最终性死掉"的专用信号
  （PLAN-047 实测复现过：注册表混入第 4 个验证人后 2/3 门限不可达，链继续
  出块而最终性冻结 8 分钟+）
- **排查**：
  ```bash
  curl -s http://<core-pod>:19585/consensus/finality      # progress/votedWeight/totalWeight
  curl -s http://<core-pod>:19585/consensus/finality-outbox # 补写队列（PLAN-018）
  curl -s http://<core-pod>:19585/consensus/validator-set   # 验证人集合
  ```
- **处置**：票**发不出** ⇒ 查 P2P 连通与对端存活（`FinalityVoteBroadcaster`）；
  票**写不进** ⇒ 查 PG（`finality_vote_outbox` attempts/oldest）；
  **门限不达** ⇒ 看 `/consensus/validator-set` 的验证人数量与质押（多余/僵死
  验证人会抬高总权重使 2/3 不可达——PLAN-047 登记的产品风险）
- **注意**：链可能仍在出块（出块与最终性是两条链路）——不要与
  `BlockchainCoreStalled` 混淆；两者同时触发说明问题在共识/存储底层

### FinalityBelowQuorum（warning · component=blockchain-core）

- **触发**：`nexus_finality_progress_percent < 100` 持续 10min
- **含义**：最新已投票 epoch 的聚合权重 10 分钟都不到门限——某验证人未投票/票丢失/
  验签失败。单次 50% 是正常的提交时快照（会翻 100%），持续 10min 才是问题
- **排查**：同上的 `/consensus/finality` + `/consensus/finality-outbox`；
  对比对端同 epoch 的 `checkpointHash` 是否一致（不一致=分叉/双签，见
  `FinalityGadget.getDetectedEquivocations`）
- **处置**：先恢复掉线验证人或补发票（outbox 补写有指数退避）；若
  `votedWeight` 占比长期停在 50%，核对验证人集合是否被治理变更清空
  （`FinalityGadget` 的指纹失效会重算总权重）；**3 验证人掉 1 个时进度会停在
  67% 而 finalized 仍可为 true（2/3 达门限）——percent 与 finalized 都要看**

## 区块采纳弃权风险告警（PLAN-052 · 2026-10-27）

`BlockAdoptionAbstainRisk`（warning · component=blockchain-core）——**原因维度**
信号，与上面两条最终性告警（结果维度）互补：本告警在**第一次
unknown-proposer defer 达到阈值（5 次/同一高度）** 时就亮，而结果维度要等
15 分钟窗口。

- **触发**：`nexus_finality_abstain_risk == 1` 持续 5m
- **含义**：某高度的区块因"validator set not synchronized"被 defer 5 次以上——
  本节点可能已停止投票（采纳卡住 ⇒ `NewBlockEvent` 不再触发 ⇒ 不产票），
  而链高照涨、服务照旧（PLAN-050 实测的"活着但弃权"形态）
- **排查**：
  ```bash
  curl -s http://<core-pod>:19585/consensus/block-outbox        # outbox 积压
  kubectl -n nexus logs <core-pod> | grep abstain-risk           # deferCount + 高度
  curl -s http://<core-pod>:19585/consensus/catch-up             # validators 摘要
  curl -s http://<core-pod>:19585/consensus/validator-set        # 回放地址对账
  ```
- **处置**：与 `/consensus/validator-set` 对账找出多余/僵死验证人（换钥重启
  会留下**新旧两个地址**）；本节点投票是否真停看 `/consensus/finality` 的
  `latestVotedEpoch` 是否还在动
- **注意（口径，勿误报也勿漏报）**：计数**按高度独立累计、只增不减**
  ⇒ `abstain_risk=1` 表示"**本进程启动以来见过**弃权风险"，**不代表当前正在
  发生**——历史 defer 过的高度会一直亮；判定"当前"请以 `latestVotedEpoch`
  是否推进 + 日志中 `abstain-risk` 行的时间戳为准
- **与 FinalityStalled 的分工**：本条=单节点、原因、最早；FinalityStalled=
  全网、结果、最重。两者同时亮 ⇒ 单节点弃权已拖垮全网门限

## 最终性 outbox 4 条告警排障手册（PLAN-073 · 2026-11-04）

指标由 `org.nexus.metrics.FinalityOutboxMetrics` 注册（nexus-core），数据源是
`FinalityOutboxManager.status()`；库读在应用内 30s 采样，**抓取不查库**。
`finality_vote_outbox` 是「票写不进库」的最后兜底：它积压时 `FinalityStalled`
未必立刻触发（其它验证人的票仍可凑够 2/3），所以这 4 条是**独立盲区信号**。
端点的 `databasePending` 自 PLAN-073 起是 `SELECT count(*)` 的**精确值**
（旧实现用 `LIMIT 64` 会低报），`databaseReadable=false` 表示读不到而不是 0 积压。

### FinalityOutboxDropping（warning · component=blockchain-core）

- **触发**：`increase(nexus_finality_outbox_dropped_total[10m]) > 0` 持续 1min
- **含义**：内存补写队列达到每 origin 256 张上限，**最老的票被永久丢弃**——
  这不是「重试失败」，不会再补写。若其它验证人仍凑够 2/3，最终性可能照常推进，
  所以 `FinalityStalled` 不一定响
- **排查**：
  ```bash
  curl -s http://<core-pod>:19585/consensus/finality-outbox   # totalDropped/localPending/receivedPending
  kubectl -n nexus logs <core-pod> | grep "Finality outbox queue full"
  ```
  日志行含被丢票的 epoch / validator / origin；同时看 `databaseReadable` /
  `databasePending` 与 PG 可用性
- **处置**：先恢复 PG 让队列排空；**丢票本身不可恢复**，需在事后从对端补票/回放。
  若丢票与 PG 故障同时出现，优先按 PG 故障处理

### FinalityOutboxBacklog（warning · component=blockchain-core）

- **触发**：`nexus_finality_outbox_database_pending > 0` 持续 10min
- **含义**：`finality_vote_outbox` 有票写不进 `finality_votes`。正常排空是秒级；
  持续积压说明 PG 写路径故障或单行反复失败
- **排查**：`GET /consensus/finality-outbox` 的 `databasePending` / `totalFailed` /
  `lastError`；查 PG 可用性与 `finality_vote_outbox.attempts` 是否在涨
- **处置**：恢复 PG；**不要手工删除 outbox 行**（它们是恢复数据）。PLAN-072 已确认
  脏行重放时会被 `submitVote` 正常拒绝并移除，不会变毒丸

### FinalityOutboxMemoryBacklog（warning · component=blockchain-core）

- **触发**：`nexus_finality_outbox_pending > 0` 持续 10min（按 `origin` 分 local/received）
- **含义**：票写库失败后留在内存队列，且 10min 内没能补写成功。与
  `FinalityOutboxBacklog` 的区别：本指标**不依赖数据库可读**，PG 完全读不到时
  仍能反映「有多少票在内存里等」
- **排查**：`GET /consensus/finality-outbox`、PG 连接、日志
  `Finality vote queued for retry`
- **处置**：同 Backlog；持续增长会逼近 256 张上限并触发 `FinalityOutboxDropping`

### FinalityOutboxUnreadable（warning · component=blockchain-core）

- **触发**：`nexus_finality_outbox_database_readable == 0` 持续 5min
- **含义**：`finality_vote_outbox` 的 `count(*)` 连续失败（PG 不可达/查询失败）。
  此时 `database_pending` 为 **NaN**，不能用「没有积压」解读；内存队列仍可观测
- **排查**：PG 连接/慢查询；`GET /consensus/finality-outbox` 的
  `databaseReadable` 与 `databasePending`
- **处置**：优先恢复 PG 连接，恢复后确认 `databaseReadable=1` 且
  `databasePending` 归零

## 对账自动调账日上限 1 条告警排障手册（20261105-0003 裁决⑤ · 2026-11-09）

指标由 `org.nexus.gateway.reconciliation.link.ReconciliationAdjustmentService`
注册（nexus-gateway，Micrometer counter），判定见 `checkDailyAutoApproveLimits`：
自然日内 AUTO_APPROVED 笔数 ≥ `daily-max-count` 或累计金额 + 本笔 >
`daily-max-total` 即命中；`enforce=false`（当前默认，#562 硬要求）期间只记不拦、
超限也照常动账，counter 照样累加 ⇒ 本条是「若开闸会被拦」的先行信号与化整为零
试探的可见性，不是资金损失信号。

### ReconciliationAdjustmentOverLimit（warning · component=reconciliation）

- **触发**：`increase(nexus_reconciliation_adjustment_over_limit_total[10m]) > 0`
  持续 5min
- **含义**：10 分钟窗口内有自动调账命中日上限（当前默认 5 笔 / 3000 元，
  `reconciliation.adjustment.daily-limits.*`；reason=count 为笔数超、
  reason=total 为金额超）。单商户「化整为零」试探或对账差异堆积都会表现为本条
- **排查**：
  ```bash
  kubectl -n nexus logs <gateway-pod> | grep "对账自动调账日上限命中"
  ```
  日志行含 merchantId / 当日笔数 / 当日累计 / 命中原因；结合对账差异来源
  （渠道侧差错还是重复调账）判断形态
- **处置**：确认是否异常；若需止血，切
  `reconciliation.adjustment.daily-limits.enforce=true`（同类事件即转
  PENDING_APPROVAL 不动账，工单会堆积）或下调 5 笔 / 3000 元阈值；分渠道阈值
  暂缓（无客户数据，0003 裁决③）

## 后续升级路径（gRPC 错误率）

当前**不告警**：gRPC 错误率——需 nexus-signing-service 暴露客户端 metrics
（2.x TODO）。

## CI 验证

`.github/workflows/k8s-sync-check.yml` 的 "PrometheusRule 静态校验" step：
- `kubectl apply --dry-run=client -f deploy/k8s/50-prometheus-rules.yaml` 验 CRD schema
- 告警数 ≥ 5（当前 18 条）
- `for:` 字段必填（避免抖动误报）

## 部署

```bash
# 1. 集群装 kube-prometheus-stack（一次性）
helm install prom prometheus-community/kube-prometheus-stack \
  --namespace monitoring --create-namespace

# 2. apply 告警
kubectl apply -f deploy/k8s/50-prometheus-rules.yaml

# 3. 验证
kubectl get prometheusrules -n nexus
# 应看到 nexuschain-alerts CRD
```

## 已知限制（诚实标注——2026-09-07 完善批）

1. **namespace 硬编码 `nexus`**：所有告警表达式的 `namespace="nexus"`
   仅匹配 prod 命名空间。dev（nexus-dev）/ staging（nexus-staging）
   集群 apply 同一文件**不会触发任何告警**——多集群多命名空间部署
   需要按环境改写表达式（或用 PrometheusRule 的 `excludedFromEnforcement`/
   生成器参数化——留待需要时做）。

2. **`MpcEngineNotReady` 表达式过宽**：`kube_pod_status_ready{namespace="nexus"} == 0`
   匹配命名空间内**所有**非 Ready Pod（不只 mpc-engine）——nexus namespace
   只跑 mpc-engine + 各 Java 服务，Java 服务 Pod 挂也会触发此"mpc"告警
   （语义有歧义但不会漏报）。精确化需加 `pod=~"mpc-engine-.*"` 匹配——
   因 kube-state-metrics 的 label 名因版本而异（pod vs pod_name），留待
   真集群验证时对齐 label 后收窄。

3. ~~**块高停滞类告警缺失**~~（2026-09-07 已补）：`nexuschain_block_height`
   随 `/actuator/prometheus` 落地，BlockchainCoreStalled 已上线（见顶部说明）。
   旁注：JVM/Pod 类新告警依赖 ServiceMonitor 抓取在线——新服务接入时勿忘
   配置，否则对应告警“已定义未生效”（与 SeataTcDown 同族，见其手册条目）。

## Alertmanager 路由（已配置——2026-09-07 完善批修正错误标注）

**此前此节错误声称"路由未做"——实际 `deploy/monitoring/kube-prometheus-stack-values.yaml`
早已含完整路由树**（kube-prometheus-stack chart 的 `alertmanager.config` 内联）：

- `severity=critical` → `critical-slack-and-email` 接收器（Slack
  #nexus-alerts-critical + 邮件 oncall@nexuschain.io），10s group_wait、
  1h repeat
- `severity=warning` → `warning-slack`（Slack #nexus-alerts），30s group_wait、
  4h repeat
- 抑制规则：critical 触发时抑制同 alertname+namespace 的 warning
- 占位值（部署时替换）：`REPLACE_ME_SLACK_WEBHOOK_URL` /
  `REPLACE_ME_SMTP_PASSWORD` / smtp host / 收件邮箱

**部署（随 kube-prometheus-stack 一起）**：

```bash
helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  -n monitoring --create-namespace \
  -f deploy/monitoring/kube-prometheus-stack-values.yaml
```

（无需独立 AlertmanagerConfig CRD——chart values 内联即权威配置。）

## 验证告警会响（部署后必做——2026-09-08 A 批）

**CI 已覆盖的部分**（每次 push 自动跑，`.github/workflows/k8s-sync-check.yml`
"Install amtool + 校验 Alertmanager 路由树" step）：
- 路由树语法（receivers/route/inhibit 全树）经 `amtool check-config` 校验
- severity 路由数 ≥ 2（critical/warning 两级防误删）

**CI 覆盖不了的部分**（占位 URL → 真值后，集群侧人工验证一次）：

```bash
# 1. 替换占位值（运维操作，不入仓）
#    deploy/monitoring/kube-prometheus-stack-values.yaml 中：
#    REPLACE_ME_SLACK_WEBHOOK_URL → 真 Slack Incoming Webhook
#    REPLACE_ME_SMTP_PASSWORD     → 真 SMTP 凭据
#    smtp.example.com:587         → 真邮件服务器
#    oncall@nexuschain.io         → 真 oncall 邮箱
#    然后重新 helm upgrade（上方部署命令）

# 2. 集群侧验证路由可达
amtool config routes test --config.file=<抽出的 am-config.yaml> \
  --tree --verify-receivers  # receivers 全部可达（URL 格式合法）

# 3. 发一条真测试告警（不打扰——用 warning 级别，确认 Slack #nexus-alerts 收到）
kubectl exec -n monitoring alertmanager-kube-prometheus-stack-alertmanager-0 \
  -- amtool alert add \
    --annotation summary="测试告警-验证通知链路" \
    --annotation description="收到即链路通；可忽略" \
    alertname="TestNotificationRoute" severity="warning"
# Slack #nexus-alerts 应在 30s 内收到 [WARNING] TestNotificationRoute
```

**验证不过时的排查顺序**：
1. `kubectl get alertmanager -n monitoring`（实例健康）
2. `amtool config routes test`（路由树匹配——告警进的是哪个 receiver）
3. Slack webhook 本身（curl 发 webhook 看 Slack 是否真有该频道）
4. Alertmanager 日志（`kubectl logs` 看发送失败原因）

## 支付/退款恢复告警（nexuschain.recovery）

`nexus-gateway` 的 `RecoveryMetrics`（默认每 60s 刷新）注册了以下 Micrometer Gauge，
`deploy/k8s/50-prometheus-rules.yaml` 的 `nexuschain.recovery` 组会通过现有
Alertmanager 路由发出告警：

| 告警 | 指标 | 条件/时长 | 级别 |
|---|---|---|---|
| `RecoveryRefundPendingApproval` | `nexus_recovery_refund_pending_approval` | `> 0`，15m | warning |
| `RecoveryRefundPendingConfirmation` | `nexus_recovery_refund_pending_confirmation` | `> 0`，15m | warning |
| `RecoveryCompletionOutboxFailed` | `nexus_recovery_completion_outbox_failed` | `> 0`，5m | critical |
| `RecoveryClearingProcessing` | `nexus_recovery_clearing_processing` | `> 0`，15m | warning |

补充：`nexus_recovery_refund_ledger_pending` 统计 SUCCEEDED 且
`ledger_posting_state` 仍为 NULL 的退款。它只在
`nexus.refund-ledger.enabled=true` 时代表待记账/卡住；默认关闭时历史成功退款也会
计入，**不配置 PrometheusRule**，仅用于面板/排障。

排查顺序：

1. 先确认 `/actuator/prometheus` 中对应 Gauge 存在且在变化。刷新失败会保留旧值并记
   WARN，所以旧值持续触发时要同时查 gateway 日志，不能只看指标归零判断已恢复。
2. 退款 pending：`GET /api/v1/recovery-admin/refunds/pending`，确认审批链接 / 渠道
   查询推进器；必要时用 `POST /api/v1/recovery-admin/refunds/{refundId}/resolve`
   （`confirmed=true` + `reason`，可带外部 `connectorRefundId` 证据）。不要重复发起退款。
3. Outbox FAILED：`GET /api/v1/recovery-admin/outbox/completion/failed`，按响应中的
   `eventType` 区分 `PAYMENT_COMPLETED` 与 `PAYMENT_WEBHOOK_<STATUS>`；修复下游后
   `POST /api/v1/recovery-admin/outbox/completion/{id}/replay`（`confirmed=true` + `reason`）。
   重放是 at-least-once。
4. 清分 PROCESSING：`GET /api/v1/recovery-admin/clearing/processing` 看
   `ledgerBooked` / `reversalExists`，有分录的用
   `POST /api/v1/recovery-admin/clearing/{orderId}/resolve`（先确认链上事实）；不要
   手工重复记账。

数据库 `alert_rules` 中的 V122/V123 默认规则与这里的 Prometheus 规则是同一信号的
两个通道；AlertEngine 的 Webhook notifier 需要显式启用
（`nexus.alert.webhook.enabled=true` + `nexus.alert.webhook.url`）。如果接收端
要求鉴权，可选配置 `nexus.alert.webhook.bearer-token`，notifier 会发送
`Authorization: Bearer <token>`；留空保持旧的未认证 webhook 契约。外部路由
凭据与值班接收人必须在部署环境中配置，仓库默认不包含真实 webhook/Slack/PagerDuty 凭据。

## 本地 Alertmanager 冒烟（不依赖外部凭据）

本地验证过 Alertmanager v0.28.1 + 临时 webhook receiver（127.0.0.1:19096）：
`route.receiver=webhook-test`，`webhook_configs.url=http://127.0.0.1:19096/hook`，
`send_resolved: true`。`POST /api/v2/alerts` 发送 `NexusLocalAlertmanagerSmoke`
后，receiver 收到 `status=firing`；再发送带 `endsAt` 的同一告警后收到
`status=resolved`。这只验证了 Alertmanager 本身的路由/通知格式，不代表仓库的
`PrometheusRule` 已在真实 Prometheus/Alertmanager 集群加载，也不包含真实
Slack/PagerDuty/SMTP 凭据；真实 receiver/值班接收仍需部署配置。

进一步本地整链冒烟（2026-12-22）：Prometheus v3.15.1（evaluation_interval 2s，
临时规则 `absent(nexus_local_never_exists_metric)` 生成
`NexusLocalPrometheusSmoke`）→ Alertmanager v0.28.1 → receiver；Prometheus
`/api/v1/alerts` 返回 firing，receiver 实际收到带 `generatorURL` 的 firing
webhook。仍是本地临时规则，不代表仓库 `PrometheusRule` 已加载到真实集群，也不
替代真实 receiver 凭据/值班配置。
