# Seata 全局回滚沙箱验收

> 状态：本地沙箱验证（2026-12-05）。**不替代**生产 Seata/多服务/HA 验收。

## 范围

验证 wallet-service 作为 Seata AT RM 在真实 Seata TC 上的行为：

- `@GlobalTransactional` 分支注册；
- 业务写入后注入异常 → 全局回滚（`undo_log` 生效，数据行不存在）；
- 无异常 → 正常提交。

不覆盖：跨服务多 RM 回滚、TC 高可用、Seata 生产参数/容量、网络分区。

## 沙箱组件

| 组件 | 地址 | 说明 |
|---|---|---|
| MySQL 8.0 | `127.0.0.1:3307` | 库 `nexus_wallet`，账号 `nexus_wallet` / `sandbox-pass` |
| Seata Server 2.5.0 | `127.0.0.1:8091` | file store 模式，仅沙箱 |
| 测试 | `SeataLiveRollbackIT` | 默认按环境变量跳过 |

## 启动沙箱

```bash
# MySQL（初始化脚本建库/账号/undo_log；密码仅沙箱使用）
docker run -d --name nc-sandbox-mysql \
  -e MYSQL_ROOT_PASSWORD=sandbox-root -e MYSQL_PASSWORD=sandbox-pass \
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
  --tests '*SeataLiveRollbackIT' --no-daemon --rerun-tasks
```

通过判据：`tests=2 failures=0`，且回滚用例断言 `wallet_audit_events` 无残留行。
本地实测连续 3 轮通过。

## 清理

```bash
docker rm -f nc-sandbox-seata nc-sandbox-mysql
```
