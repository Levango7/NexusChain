# Seata 全局回滚沙箱验收

> 状态：本地沙箱验证（2026-12-05）。**不替代**生产 Seata/多服务/HA 验收。

## 范围

验证 wallet-service 作为 Seata AT RM 在真实 Seata TC 上的行为：

- `@GlobalTransactional` 分支注册；
- 业务写入后注入异常 → 全局回滚（`undo_log` 生效，数据行不存在）；
- 无异常 → 正常提交；
- **payout 扣账事务形态**：阶段3 REQUIRES_NEW 先提交状态，随后扣账 REQUIRES_NEW
  失败但被调用方捕获 → 状态行必须保留（防止扣账异常触发全局回滚、抹掉已上链状态）。

不覆盖：跨服务多 RM 回滚、TC 高可用、Seata 生产参数/容量、网络分区。

> 2026-12-06 起，生产提现执行（`DefaultWithdrawalApprovalService`）已移除
> `@GlobalTransactional`，改为本地三阶段状态机 + 执行 marker 恢复。本文件里的
> payout 探针只验证 Seata 分支织入与**旧** debit 回滚形态，不再镜像当前生产路径；
> 探针只写 `wallet_audit_events`，不能作为 `custody_ledger_entries` 闭合或新状态机
> 正确性的证据。

## 沙箱组件

| 组件 | 地址 | 说明 |
|---|---|---|
| MySQL 8.0 | `127.0.0.1:3307` | 库 `nexus_wallet`，账号 `nexus_wallet`，密码由 `MYSQL_SANDBOX_PASSWORD` 提供（沙箱一次性凭证，不写入仓库） |
| Seata Server 2.5.0 | `127.0.0.1:8091` | file store 模式，仅沙箱 |
| 测试 | `SeataLiveRollbackIT` + `SeataPayoutPatternProbeIT` | 默认按环境变量跳过 |

## 启动沙箱

```bash
# MySQL（初始化脚本建库/账号/undo_log；密码仅沙箱使用）
docker run -d --name nc-sandbox-mysql \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_SANDBOX_ROOT_PASSWORD" \
  -e MYSQL_PASSWORD="$MYSQL_SANDBOX_PASSWORD" \
  -p 3307:3306 \
  -v "F:/Nexus/NexusChain/deploy/config/init-mysql-dbs.sh:/docker-entrypoint-initdb.d/init-mysql-dbs.sh:ro" \
  mysql:8.0

# Seata（file store，无需 Nacos）
docker run -d --name nc-sandbox-seata \
  -p 8091:8091 -p 7091:7091 \
  -e STORE_MODE=file -e SEATA_PORT=8091 \
  nexuschain/seata-server:2.5.0-mysqldrv
```

Seata 镜像由 `deploy/seata/Dockerfile` 构建（需要 MySQL 驱动已放入其 `lib/`）：

```bash
docker build -t nexuschain/seata-server:2.5.0-mysqldrv deploy/seata
```

## 运行

```bash
SEATA_LIVE_IT=true JAVA_HOME=/path/to/jdk17 \
  ./gradlew :nexus-wallet-service:test \
  --tests '*SeataLiveRollbackIT' \
  --tests '*SeataPayoutPatternProbeIT' \
  --no-daemon --rerun-tasks
```

通过判据：`tests=5 failures=0`（回滚 2 + payout 形态 3），且回滚用例断言
`wallet_audit_events` 无残留行；payout 形态用例断言扣账失败被捕获后 STATUS 行仍在。

## 假绿防线（2026-12-05 实测踩坑）

Seata 的全局事务扫描器**不会给测试 `@Bean` 手工注册的内部类织入**
`@GlobalTransactional`。那种写法下 `RootContext.getXID()` 为 null；若测试再用
`assertThrows(IllegalStateException.class)` 包住调用，缺少 XID 的断言异常会被一并
吞掉，测试会「看起来回滚通过」但实际没有全局事务。

因此事务 Bean 必须是**顶层 public `@Service`**（`SeataLiveTxService` /
`SeataProbeService`），且测试在调用前断言 `AopUtils.isAopProxy(bean)`；缺 XID 时抛
`AssertionError`（不会被 `IllegalStateException` 的断言吞掉）。

真实验证结果：`SeataLiveRollbackIT` 2/2、`SeataPayoutPatternProbeIT` 3/3，`failures=0`。

> 口径边界：这两个探针写的是 `wallet_audit_events`，**不是**
> `custody_ledger_entries` / `custody_balances`。它们只能证明 Seata 分支织入与
> 旧 debit 形态的回滚语义，不能作为 ledger 已闭合或生产 Seata 就绪的证据。

## 清理

```bash
docker rm -f nc-sandbox-seata nc-sandbox-mysql
```
