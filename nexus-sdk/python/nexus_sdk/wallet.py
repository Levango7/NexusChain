"""NexusChain SDK 钱包模块（真实信封契约）。

余额/nonce/交易历史查询走 nexus-core JSON-RPC；交易提交走
nexus-wallet-service HTTP（core 无 nexus_sendRawTransaction——签名与
密钥管控是 wallet-service 的架构职责，SDK 不持私钥）。
"""

import json
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional

from .address import validate_address


class WalletManager:
    """钱包查询与交易提交管理器。"""

    def __init__(self, client):
        self._client = client

    # ------------------------------------------------------------------
    # 查询（nexus-core JSON-RPC）
    # ------------------------------------------------------------------

    def get_balance(self, address: str) -> int:
        """NEX 余额（最小单位）。

        Envelope: nexus_getBalance → {"balance": "<decimal string>"}
        """
        result = self._client.rpc_call("nexus_getBalance", [address])
        if not isinstance(result, dict) or "balance" not in result:
            raise ValueError(f"unexpected balance envelope: {result!r}")
        return int(result["balance"])

    def get_nonce(self, address: str) -> int:
        """下一 nonce。

        Envelope: nexus_getTransactionCount → {"count": <int>}
        """
        result = self._client.rpc_call("nexus_getTransactionCount", [address])
        if not isinstance(result, dict) or "count" not in result:
            raise ValueError(f"unexpected count envelope: {result!r}")
        return int(result["count"])

    def get_transactions_by_address(self, address: str, limit: int = 20) -> List[Dict[str, Any]]:
        """按地址查交易（nexus_getTransactionsByAddress → dict[]）。"""
        result = self._client.rpc_call("nexus_getTransactionsByAddress", [address, limit])
        if not isinstance(result, list):
            raise ValueError(f"unexpected transaction list envelope: {type(result)}")
        return [tx for tx in result if isinstance(tx, dict)]

    # ------------------------------------------------------------------
    # 出款申请（nexus-wallet-service HTTP，三步 SoD 流第一步）
    # ------------------------------------------------------------------

    def request_withdrawal(self, to: str, amount: Any, currency: str = "NEX") -> Dict[str, Any]:
        """向 wallet-service 提交一笔提现申请，返回 WithdrawalRequest（dict）。

        wallet-service 没有「一次调用即转账」端点：出款是三步制
        ``POST /api/v1/wallet/withdrawal/request`` → 审批人 ``.../approve``（需
        APPROVER JWT）→ 执行 ``.../execute``。本方法只做第一步，后续审批与执行
        是独立授权步骤（SDK 不代替审批）。

        Requires Client(wallet_service_url=...)；Authorization Bearer 须是带
        OPERATOR 角色的 JWT。2027-01-01 修复：此前 submit_transfer 调用的
        ``/api/v1/transfers`` 在 wallet-service 里并不存在（只有 /api/v1/wallet/*）。
        """
        if not self._client.wallet_service_url:
            raise ValueError(
                "wallet_service_url is required for request_withdrawal "
                "(withdrawals go through nexus-wallet-service, not core JSON-RPC)"
            )
        if not validate_address(to):
            raise ValueError(f"invalid to address: {to!r}")

        qs = urllib.parse.urlencode({
            "to": to, "amount": str(amount), "currency": currency,
        })
        req = urllib.request.Request(
            self._client.wallet_service_url.rstrip("/")
            + "/api/v1/wallet/withdrawal/request?" + qs,
            method="POST",
        )
        if self._client.api_key:
            req.add_header("Authorization", f"Bearer {self._client.api_key}")

        with urllib.request.urlopen(req, timeout=self._client.timeout) as resp:
            body = json.loads(resp.read().decode("utf-8"))

        if not isinstance(body, dict) or not body.get("requestId"):
            raise ValueError(f"wallet-service withdrawal request response missing requestId: {body!r}")
        return body

    def submit_transfer(self, from_addr: str, to: str, amount: int) -> str:
        """已废弃：wallet-service 没有单调用转账端点，见 :meth:`request_withdrawal`。"""
        raise ValueError(
            "submit_transfer is not available: wallet-service exposes no single-call "
            "transfer endpoint. Use request_withdrawal() (SoD: request -> approve -> execute)."
        )
