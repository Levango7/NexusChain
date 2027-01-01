/**
 * NexusChain SDK 钱包管理模块（v2.2.0 补真，2026-09-01）。
 *
 * 查询走 nexus-core JSON-RPC 真实信封；交易提交走 nexus-wallet-service
 * HTTP（core 无 nexus_sendRawTransaction——签名与密钥管控是 wallet-service
 * 的架构职责，SDK 不持私钥）。地址校验为纯本地实现（Base58 + 25 字节 +
 * keccak 双哈希校验尾，对齐 Java KeystoreAction.verifyAddress）。
 */

import type { RpcClient } from './rpc';
import type { WalletInfo } from './types';
import { validateAddress } from './address';
import axios from 'axios';

/** 钱包管理器 */
export class WalletManager {
  private readonly rpcClient: RpcClient;
  private readonly network: string;
  private readonly walletServiceUrl?: string;
  private readonly apiKey?: string;

  constructor(
    rpcClient: RpcClient,
    network: string,
    walletServiceUrl?: string,
    apiKey?: string,
  ) {
    this.rpcClient = rpcClient;
    this.network = network;
    this.walletServiceUrl = walletServiceUrl;
    this.apiKey = apiKey;
  }

  /**
   * 创建新钱包。
   *
   * 架构决策（非缺陷）：密钥生成由 wallet-service 执行（KMS、轮换、审计
   * 策略集中管控），SDK 不在客户端生成私钥。调用 wallet-service 的
   * /api/v1/wallets 端点。
   */
  async create(): Promise<WalletInfo> {
    throw new Error(
      'WalletManager.create: key generation is wallet-service\'s domain ' +
        '(KMS/rotation/audit). POST /api/v1/wallets on nexus-wallet-service.',
    );
  }

  /** NEX 余额（最小单位）。信封：nexus_getBalance → {"balance":"<decimal>"}。 */
  async getBalance(address: string): Promise<string> {
    const result = (await this.rpcClient.call('nexus_getBalance', [address, 'latest'])) as unknown;
    if (typeof result === 'object' && result !== null) {
      const obj = result as Record<string, unknown>;
      if (obj.balance !== undefined) return String(obj.balance);
    }
    return String(result);
  }

  /** 下一 nonce。信封：nexus_getTransactionCount → {"count":N}。 */
  async getNonce(address: string): Promise<number> {
    const result = (await this.rpcClient.call('nexus_getTransactionCount', [address])) as unknown;
    if (typeof result === 'object' && result !== null) {
      const c = (result as Record<string, unknown>).count;
      if (c !== undefined) return Number(c);
    }
    throw new Error(`unexpected count envelope: ${typeof result}`);
  }

  /** 按地址查交易（nexus_getTransactionsByAddress → dict[]）。 */
  async getTransactionsByAddress(address: string, limit = 20): Promise<Record<string, unknown>[]> {
    const result = (await this.rpcClient.call('nexus_getTransactionsByAddress', [address, limit])) as unknown;
    if (Array.isArray(result)) return result as Record<string, unknown>[];
    throw new Error(`unexpected transaction list envelope: ${typeof result}`);
  }

  /** 本地地址校验（Base58 + 25 字节 + keccak 双哈希校验尾，不联网）。 */
  validateAddress(address: string): boolean {
    return validateAddress(address);
  }

  /**
   * 向 wallet-service 提交一笔提现申请（三步 SoD 出款流的第一步）。
   *
   * <p>wallet-service 没有「一次调用即转账」端点：出款是三步制
   * `POST /api/v1/wallet/withdrawal/request` → 审批人 `POST .../approve`（需
   * APPROVER JWT）→ 执行 `POST .../execute`。本方法只做第一步，返回
   * WithdrawalRequest（requestId/status=PENDING 等，后续审批与执行为独立
   * 授权步骤，SDK 不代替审批）。需要 walletServiceUrl，且 Authorization
   * Bearer 须是带 OPERATOR 角色的 JWT（wallet-service 端点 @PreAuthorize）。</p>
   *
   * <p>2027-01-01 修复：此前 submitTransfer 调用的是并不存在的
   * `POST /api/v1/transfers`（wallet-service 控制器只有 /api/v1/wallet/*），
   * 且 mock 测试固化了错误端点。</p>
   */
  async requestWithdrawal(
    to: string,
    amount: string,
    currency = 'NEX',
  ): Promise<Record<string, unknown>> {
    if (!this.walletServiceUrl) {
      throw new Error(
        'walletServiceUrl is required for requestWithdrawal ' +
          '(withdrawals go through nexus-wallet-service, not core JSON-RPC)',
      );
    }
    if (!validateAddress(to)) throw new Error(`invalid to address: ${to}`);

    const resp = await axios.post(
      `${this.walletServiceUrl.replace(/\/$/, '')}/api/v1/wallet/withdrawal/request`,
      null,
      {
        params: { to, amount, currency },
        headers: {
          ...(this.apiKey ? { Authorization: `Bearer ${this.apiKey}` } : {}),
        },
      },
    );
    const body = resp.data as Record<string, unknown> | null;
    if (!body || typeof body !== 'object' || typeof body.requestId !== 'string' || !body.requestId) {
      throw new Error(
        `wallet-service withdrawal request response missing requestId: ${JSON.stringify(body)}`,
      );
    }
    return body;
  }

  /**
   * @deprecated wallet-service 没有单调用转账端点——出款必须走三步 SoD 提现流：
   * 用 {@link requestWithdrawal} 提交申请，由审批人批准、执行。
   */
  async submitTransfer(_from: string, _to: string, _amount: string): Promise<string> {
    throw new Error(
      'submitTransfer is not available: wallet-service exposes no single-call transfer endpoint. ' +
        'Use requestWithdrawal() (SoD: request -> approve -> execute).',
    );
  }
}
