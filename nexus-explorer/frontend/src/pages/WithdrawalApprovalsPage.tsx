import React, { useState, useEffect, useCallback, useRef } from "react";
import { Link } from "react-router-dom";
import {
  AlertTriangle,
  ShieldAlert,
  ArrowLeft,
  CheckCircle2,
  XCircle,
  PlayCircle,
  RefreshCw,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, Badge, Loading, Modal, type BadgeTone } from "../components/ui";
import { PageHeader } from "../components/layout/PageHeader";
import {
  listPendingWithdrawals,
  listUnverifiedWithdrawals,
  getCustodyBalance,
  checkWhitelist,
  openApprovalSession,
  approveWithdrawal,
  rejectWithdrawal,
  executeWithdrawal,
  reconcileWithdrawal,
  WalletApiError,
  type WithdrawalRequestDto,
  type CustodyBalanceDto,
  type ApprovalSession,
} from "../api/wallet";
import { formatDateTime } from "../utils/format";

/**
 * WithdrawalApprovalsPage — 托管钱包提现审批台（只读）。
 *
 * <h3>鉴权形态（FE-017）</h3>
 * <p>浏览器不再直连 wallet-service，也不再手填/保存 JWT：请求统一走同源
 * BFF <code>/api/wallet/*</code>，服务身份 JWT 由 BFF 注入。BFF 只放行只读端点
 * （待办/余额/白名单）；批准、拒绝、执行需要可审计的审批人身份，在统一登录
 * （BE-016）落地前返回 403，页面把该状态显式呈现给用户。</p>
 *
 * <h3>为什么不让 BFF 代批</h3>
 * <p>网关/BFF 自签服务 JWT 只会得到 <code>subject=nexus-gateway</code> 的服务身份。
 * 若由它代所有人批准，审批流形同虚设，且审计记录无法指向真实审批人。</p>
 *
 * <h3>页面做五件事</h3>
 * <ol>
 *   <li>列待审批队列（`GET /withdrawal/pending`）；</li>
 *   <li>对每笔**自动核对收款地址是否在白名单**（`GET /whitelist/check`）——
 *       未加白的提现是高风险信号，必须在批准前看到；</li>
 *   <li>显示托管余额（`GET /custody/balance`）作为上下文；</li>
 *   <li>列待人工核对队列（`GET /withdrawal/unverified`，状态 `EXECUTED_UNVERIFIED`）——
 *       执行腿结果不明时资金可能已转出，需人工到链上核对后裁决为已出账/未出账
 *       （`POST /withdrawal/reconcile`，需审批会话）；</li>
 *   <li>写操作按钮保留但禁用，并提示受控终端 / 统一登录路径。</li>
 * </ol>
 */
const WithdrawalApprovalsPage: React.FC = () => {
  const { t, i18n } = useTranslation();

  const [items, setItems] = useState<WithdrawalRequestDto[]>([]);
  /** 待人工核对队列（EXECUTED_UNVERIFIED）：执行腿结果不明，需人工裁决。 */
  const [unverified, setUnverified] = useState<WithdrawalRequestDto[]>([]);
  /** 待核对队列的独立错误态：它失败不应把待审批队列一起清空。 */
  const [unverifiedError, setUnverifiedError] = useState<ErrorState>({ kind: null, message: "" });
  const [balance, setBalance] = useState<CustodyBalanceDto | null>(null);
  /** 地址 → 是否在白名单；null = 尚未查/查询失败 */
  const [whitelist, setWhitelist] = useState<Record<string, boolean | null>>({});

  const [loading, setLoading] = useState(false);
  /** 手动刷新中的独立态：避免与"首轮整页 loading"耦合（首轮只允许一次整页 Spinner）。 */
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<ErrorState>({ kind: null, message: "" });

  // === 审批会话（受控审批）：operator token 只发 BFF，页面仅保留 10 分钟会话 ===
  const [session, setSession] = useState<ApprovalSession | null>(null);
  const [sessionFormOpen, setSessionFormOpen] = useState(false);
  const [approverInput, setApproverInput] = useState("");
  const [operatorToken, setOperatorToken] = useState("");
  const [sessionError, setSessionError] = useState("");
  const [busyId, setBusyId] = useState<string | null>(null);
  const [actionError, setActionError] = useState("");
  const [rejectTarget, setRejectTarget] = useState<WithdrawalRequestDto | null>(null);
  const [rejectReason, setRejectReason] = useState("");
  // === 人工核对裁决（EXECUTED_UNVERIFIED）：executed=true 需 txHash，false 需 note ===
  const [reconcileTarget, setReconcileTarget] = useState<{
    item: WithdrawalRequestDto;
    executed: boolean;
  } | null>(null);
  const [reconcileTxHash, setReconcileTxHash] = useState("");
  const [reconcileNote, setReconcileNote] = useState("");

  // 请求竞态守卫：只有最新一轮响应才允许写入 state（与 OrchestrationDashboard 同构）
  const fetchSeq = useRef(0);
  const isFirstLoad = useRef(true);

  /** 把 WalletApiError 翻译成用户能理解的三类错误。 */
  const describeError = useCallback(
    (err: unknown): ErrorState => {
      if (err instanceof WalletApiError) {
        // 会话过期：提示重新开启（这是唯一由用户可恢复的 401）
        if (err.code === "WALLET_APPROVAL_SESSION_REQUIRED") {
          return { kind: "auth", message: t("approvals.sessionExpired") };
        }
        // 401/403 其余情况：BFF 未配置凭证或钱包角色不足，用户侧无法自救
        if (err.status === 401 || err.status === 403) {
          return { kind: "auth", message: t("approvals.serviceUnavailable") };
        }
        return {
          kind: "network",
          message: t("approvals.requestFailed", { status: err.status, message: err.message }),
        };
      }
      return {
        kind: "network",
        message: err instanceof Error ? err.message : t("approvals.unknownError"),
      };
    },
    [t],
  );

  const fetchData = useCallback(
    async (opts: { manual?: boolean } = {}) => {
      const seq = ++fetchSeq.current;
      if (isFirstLoad.current) setLoading(true);
      if (opts.manual) setRefreshing(true);
      setError({ kind: null, message: "" });

      try {
        // 顺序 await：首个 401 立即短路，避免被 Promise.all 掩盖
        const pending = await listPendingWithdrawals();
        const bal = await getCustodyBalance();

        if (seq !== fetchSeq.current) return;

        const list = Array.isArray(pending) ? pending : [];
        setItems(list);
        setBalance(bal ?? null);

        // 待人工核对队列单独失败：不能拖垮待审批队列，但也不能静默显示为空列表
        try {
          const unverifiedList = await listUnverifiedWithdrawals();
          if (seq !== fetchSeq.current) return;
          setUnverified(Array.isArray(unverifiedList) ? unverifiedList : []);
          setUnverifiedError({ kind: null, message: "" });
        } catch (err) {
          if (seq !== fetchSeq.current) return;
          setUnverified([]);
          setUnverifiedError(describeError(err));
        }

        // 白名单核对：对每个收款地址并发查询；单条失败只标记为 null，不影响整页
        const addresses = Array.from(new Set(list.map((x) => x.toAddress).filter(Boolean)));
        const results = await Promise.all(
          addresses.map(async (addr) => {
            try {
              const r = await checkWhitelist(addr);
              return [addr, Boolean(r?.whitelisted)] as const;
            } catch {
              return [addr, null] as const;
            }
          }),
        );
        if (seq !== fetchSeq.current) return;
        setWhitelist(Object.fromEntries(results));
      } catch (err) {
        if (seq !== fetchSeq.current) return;
        setError(describeError(err));
        setItems([]);
        setUnverified([]);
        setBalance(null);
        setWhitelist({});
      } finally {
        if (seq === fetchSeq.current) {
          isFirstLoad.current = false;
          setLoading(false);
          setRefreshing(false);
        }
      }
    },
    [describeError],
  );

  useEffect(() => {
    fetchData();
    // 30s 轮询：审批队列不需要 8s 那么密，但也不能让人看陈旧数据
    const iv = setInterval(() => {
      fetchData();
    }, 30_000);
    return () => clearInterval(iv);
  }, [fetchData]);

  /** 会话是否仍有效（10 分钟 TTL，由 BFF 判定；这里只做 UI 提前禁用）。 */
  const sessionValid = session !== null && session.expiresAt > Date.now();

  const handleOpenSession = async (e: React.FormEvent) => {
    e.preventDefault();
    setSessionError("");
    try {
      const opened = await openApprovalSession(operatorToken.trim(), approverInput.trim());
      setSession(opened);
      setSessionFormOpen(false);
      setOperatorToken("");
    } catch (err) {
      setSessionError(describeError(err).message);
    }
  };

  /** 统一的动作执行器：置 busy、调接口（携带审批会话）、刷新、错误归一。 */
  const runAction = async (id: string, fn: () => Promise<unknown>) => {
    if (!session) return;
    setBusyId(id);
    setActionError("");
    try {
      await fn();
      await fetchData();
    } catch (err) {
      setActionError(describeError(err).message);
    } finally {
      setBusyId(null);
    }
  };

  /** 打开人工核对裁决弹窗（已出账需 txHash / 未出账需 note）。 */
  const openReconcile = (item: WithdrawalRequestDto, executed: boolean) => {
    setReconcileTarget({ item, executed });
    setReconcileTxHash("");
    setReconcileNote("");
  };

  /** 提交裁决：成功后 runAction 会同时刷新待核对与待审批两个队列。 */
  const submitReconcile = () => {
    const target = reconcileTarget;
    if (!target) return;
    const txHash = reconcileTxHash.trim();
    const note = reconcileNote.trim();
    setReconcileTarget(null);
    setReconcileTxHash("");
    setReconcileNote("");
    runAction(target.item.requestId, () =>
      reconcileWithdrawal({
        approvalId: target.item.requestId,
        executed: target.executed,
        ...(target.executed ? { txHash } : { note }),
        sessionId: session?.sessionId ?? "",
      }),
    );
  };

  const statusTone = (s: WithdrawalRequestDto["status"]): BadgeTone => {
    switch (s) {
      case "EXECUTED":
        return "success";
      case "APPROVED":
      case "EXECUTING":
      case "AWAITING_APPROVAL":
        // 大额签名转人工审批（signing 2001）——非终态，黄色提示等待。
        return "warning";
      case "EXECUTED_UNVERIFIED":
        // 签名已执行但哈希缺失，钱可能已出——最危险态，红色且措辞需人工核对。
        return "danger";
      case "FAILED":
      case "REJECTED":
        return "danger";
      default:
        return "neutral";
    }
  };

  const fmtTime = (v: string | null): string => formatDateTime(v, i18n.language);

  const wlBadge = (addr: string) => {
    const state = whitelist[addr];
    if (state === undefined || state === null) {
      return (
        <Badge tone="neutral" icon={null}>
          {t("approvals.whitelistUnknown")}
        </Badge>
      );
    }
    return state ? (
      <Badge tone="success" icon={null}>
        {t("approvals.whitelisted")}
      </Badge>
    ) : (
      <Badge tone="danger" icon={null}>
        {t("approvals.notWhitelisted")}
      </Badge>
    );
  };

  return (
    <div className="min-h-screen bg-bg text-fg">
      <PageHeader maxWidth="max-w-6xl" innerClassName="justify-between gap-4">
        <div className="flex items-center gap-3 min-w-0">
          <Link
            to="/"
            className="flex items-center gap-1 text-accent hover:text-accent-hover text-sm shrink-0 transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <ArrowLeft size={14} />
            {t("approvals.back")}
          </Link>
          <span className="text-xs text-muted font-mono truncate hidden sm:inline">
            {t("approvals.title")}
          </span>
        </div>
        <div className="flex items-center gap-2 shrink-0">
          <Button
            variant="ghost"
            size="sm"
            leadingIcon={<RefreshCw size={14} />}
            onClick={() => fetchData({ manual: true })}
            loading={refreshing}
          >
            {t("common.refresh")}
          </Button>
        </div>
      </PageHeader>

      <main className="max-w-6xl mx-auto px-4 py-6">
        {/* === 审批会话（受控审批）：有会话才允许写操作 === */}
        <div className="mb-6 px-4 py-3 rounded-md border border-warn/60 bg-warn/10 text-warn text-sm">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <span className="flex items-start gap-2">
              <ShieldAlert
                size={16}
                strokeWidth={2}
                aria-hidden="true"
                className="mt-0.5 shrink-0"
              />
              <span>
                <strong className="font-medium">
                  {sessionValid
                    ? t("approvals.sessionActive", { approver: session?.approver ?? "" })
                    : t("approvals.readOnlyTitle")}
                </strong>
                <span className="block mt-0.5">
                  {sessionValid
                    ? t("approvals.sessionExpires", {
                        time: new Date(session?.expiresAt ?? 0).toLocaleTimeString(i18n.language),
                      })
                    : t("approvals.readOnlyHint")}
                </span>
              </span>
            </span>
            {sessionValid ? (
              <Button variant="ghost" size="sm" onClick={() => setSession(null)}>
                {t("approvals.closeSession")}
              </Button>
            ) : (
              <Button variant="primary" size="sm" onClick={() => setSessionFormOpen((v) => !v)}>
                {t("approvals.openSession")}
              </Button>
            )}
          </div>
          {!sessionValid && sessionFormOpen && (
            <form
              onSubmit={handleOpenSession}
              className="mt-3 grid grid-cols-1 sm:grid-cols-[1fr,1.5fr,auto] gap-2 items-end"
            >
              <div>
                <label htmlFor="approver-name" className="block text-xs mb-1">
                  {t("approvals.approverName")}
                </label>
                <input
                  id="approver-name"
                  value={approverInput}
                  onChange={(e) => setApproverInput(e.target.value)}
                  placeholder={t("approvals.approverNamePlaceholder")}
                  className="w-full bg-surface-2 border border-border-strong rounded-md px-3 py-2 text-sm text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus"
                />
              </div>
              <div>
                <label htmlFor="operator-token" className="block text-xs mb-1">
                  {t("approvals.operatorToken")}
                </label>
                <input
                  id="operator-token"
                  type="password"
                  value={operatorToken}
                  onChange={(e) => setOperatorToken(e.target.value)}
                  placeholder={t("approvals.operatorTokenPlaceholder")}
                  className="w-full bg-surface-2 border border-border-strong rounded-md px-3 py-2 text-sm font-mono text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus"
                />
              </div>
              <Button
                type="submit"
                size="sm"
                disabled={!approverInput.trim() || !operatorToken.trim()}
              >
                {t("approvals.openSession")}
              </Button>
            </form>
          )}
          {sessionError && (
            <p role="alert" className="mt-2 text-danger text-xs">
              {sessionError}
            </p>
          )}
        </div>

        {actionError && (
          <div
            role="alert"
            className="mb-6 px-4 py-3 rounded-md border border-danger/60 bg-danger/10 text-danger text-sm flex items-center gap-2"
          >
            <AlertTriangle size={16} strokeWidth={2} aria-hidden="true" />
            {actionError}
          </div>
        )}

        {/* === 错误横幅 === */}
        {error.kind === "auth" && (
          <div
            role="alert"
            className="mb-6 px-4 py-3 rounded-md border border-warn/60 bg-warn/10 text-warn text-sm flex items-center gap-2"
          >
            <ShieldAlert size={16} strokeWidth={2} aria-hidden="true" />
            {error.message}
          </div>
        )}
        {error.kind === "network" && (
          <div
            role="alert"
            className="mb-6 px-4 py-3 rounded-md border border-danger/60 bg-danger/10 text-danger text-sm flex items-center gap-2"
          >
            <AlertTriangle size={16} strokeWidth={2} aria-hidden="true" />
            {error.message}
          </div>
        )}
        {loading && (
          <div className="py-12 flex justify-center">
            <Loading label={t("common.loading")} />
          </div>
        )}

        {!loading && (
          <>
            {/* === 托管余额上下文 === */}
            {balance && (
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-4 mb-6">
                <div className="bg-surface border border-border rounded-lg px-4 py-3">
                  <div className="text-xs text-muted uppercase tracking-caps">
                    {t("approvals.hotBalance")}
                  </div>
                  <div className="text-lg font-medium text-fg mt-1 font-mono">
                    {balance.hot != null ? String(balance.hot) : "—"}
                  </div>
                </div>
                <div className="bg-surface border border-border rounded-lg px-4 py-3">
                  <div className="text-xs text-muted uppercase tracking-caps">
                    {t("approvals.coldBalance")}
                  </div>
                  <div className="text-lg font-medium text-fg mt-1 font-mono">
                    {balance.cold != null ? String(balance.cold) : "—"}
                  </div>
                </div>
              </div>
            )}

            {/* === 待人工核对（EXECUTED_UNVERIFIED）：执行腿结果不明，必须人工裁决 === */}
            <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-caps mb-3">
              {t("approvals.unverifiedTitle", { n: unverified.length })}
            </h2>
            <p className="text-xs text-muted mb-3">{t("approvals.unverifiedHint")}</p>

            {unverifiedError.kind !== null && (
              <div
                role="alert"
                className="mb-3 px-4 py-3 rounded-md border border-danger/60 bg-danger/10 text-danger text-sm flex items-center gap-2"
              >
                <AlertTriangle size={16} strokeWidth={2} aria-hidden="true" />
                {unverifiedError.message}
              </div>
            )}

            {unverified.length === 0 && unverifiedError.kind === null && (
              <p className="text-muted text-sm">{t("approvals.unverifiedEmpty")}</p>
            )}

            <div className="space-y-3 mb-6">
              {unverified.map((it) => {
                const busy = busyId === it.requestId;
                return (
                  <div
                    key={it.requestId}
                    className="bg-surface border border-danger/60 rounded-lg px-4 py-3"
                  >
                    <div className="flex flex-wrap items-start justify-between gap-3">
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2 flex-wrap">
                          <span className="text-base font-medium text-fg font-mono">
                            {String(it.amount)} {it.currency}
                          </span>
                          <Badge tone={statusTone(it.status)}>{it.status}</Badge>
                        </div>
                        <div className="text-xs text-muted mt-1 break-all font-mono">
                          {it.toAddress}
                        </div>
                        <div className="text-xs text-muted mt-1">
                          {t("approvals.unverifiedMeta", {
                            id: it.requestId,
                            time: fmtTime(it.createdAt),
                          })}
                        </div>
                        {it.rejectionReason && (
                          <div className="text-xs text-danger mt-1 flex items-start gap-1">
                            <AlertTriangle size={12} aria-hidden="true" className="mt-0.5" />
                            <span className="break-words">
                              {t("approvals.reconcileReason", { reason: it.rejectionReason })}
                            </span>
                          </div>
                        )}
                      </div>

                      <div className="flex items-center gap-2 shrink-0">
                        <Button
                          variant="primary"
                          size="sm"
                          leadingIcon={<CheckCircle2 size={14} />}
                          loading={busy}
                          disabled={!sessionValid}
                          title={!sessionValid ? t("approvals.sessionRequired") : undefined}
                          onClick={() => openReconcile(it, true)}
                        >
                          {t("approvals.reconcileExecuted")}
                        </Button>
                        <Button
                          variant="danger"
                          size="sm"
                          leadingIcon={<XCircle size={14} />}
                          disabled={!sessionValid || busy}
                          title={!sessionValid ? t("approvals.sessionRequired") : undefined}
                          onClick={() => openReconcile(it, false)}
                        >
                          {t("approvals.reconcileNotExecuted")}
                        </Button>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>

            {/* === 待审批队列 === */}
            <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-caps mb-3">
              {t("approvals.pendingTitle", { n: items.length })}
            </h2>

            {items.length === 0 && <p className="text-muted text-sm">{t("approvals.noPending")}</p>}

            <div className="space-y-3">
              {items.map((it) => {
                const notWhitelisted = whitelist[it.toAddress] === false;
                const busy = busyId === it.requestId;
                return (
                  <div
                    key={it.requestId}
                    className={`bg-surface border rounded-lg px-4 py-3 ${
                      notWhitelisted ? "border-danger/60" : "border-border"
                    }`}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-3">
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2 flex-wrap">
                          <span className="text-base font-medium text-fg font-mono">
                            {String(it.amount)} {it.currency}
                          </span>
                          <Badge tone={statusTone(it.status)}>{it.status}</Badge>
                          {wlBadge(it.toAddress)}
                        </div>
                        <div className="text-xs text-muted mt-1 break-all font-mono">
                          {it.toAddress}
                        </div>
                        <div className="text-xs text-muted mt-1">
                          {t("approvals.meta", {
                            approved: it.approvedCount,
                            required: it.requiredApprovers ?? "—",
                            time: fmtTime(it.createdAt),
                          })}
                        </div>
                        {notWhitelisted && (
                          <div className="text-xs text-danger mt-1 flex items-center gap-1">
                            <AlertTriangle size={12} aria-hidden="true" />
                            {t("approvals.notWhitelistedWarn")}
                          </div>
                        )}
                      </div>

                      <div className="flex items-center gap-2 shrink-0">
                        <Button
                          variant="primary"
                          size="sm"
                          leadingIcon={<CheckCircle2 size={14} />}
                          loading={busy}
                          disabled={!sessionValid}
                          title={!sessionValid ? t("approvals.sessionRequired") : undefined}
                          onClick={() =>
                            runAction(it.requestId, () =>
                              approveWithdrawal(it.requestId, session?.sessionId ?? ""),
                            )
                          }
                        >
                          {t("approvals.approve")}
                        </Button>
                        <Button
                          variant="danger"
                          size="sm"
                          leadingIcon={<XCircle size={14} />}
                          disabled={!sessionValid || busy}
                          title={!sessionValid ? t("approvals.sessionRequired") : undefined}
                          onClick={() => {
                            setRejectTarget(it);
                            setRejectReason("");
                          }}
                        >
                          {t("approvals.reject")}
                        </Button>
                      </div>
                    </div>

                    {/* 已获批准（或执行中/执行完）时，给出"执行"入口 */}
                    {(it.status === "APPROVED" || it.status === "EXECUTING") && (
                      <div className="mt-3 pt-3 border-t border-border flex items-center justify-between gap-3">
                        <span className="text-xs text-muted">{t("approvals.executeHint")}</span>
                        <Button
                          variant="secondary"
                          size="sm"
                          leadingIcon={<PlayCircle size={14} />}
                          loading={busy}
                          disabled={!sessionValid}
                          title={!sessionValid ? t("approvals.sessionRequired") : undefined}
                          onClick={() =>
                            runAction(it.requestId, () =>
                              executeWithdrawal(it.requestId, session?.sessionId ?? ""),
                            )
                          }
                        >
                          {t("approvals.execute")}
                        </Button>
                      </div>
                    )}

                    {it.chainTxHash && (
                      <div className="mt-2 text-xs text-muted font-mono break-all">
                        tx: {it.chainTxHash}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          </>
        )}
      </main>

      {/* === 拒绝原因弹窗（wallet-service 的 reject 要求 reason）=== */}
      <Modal
        open={rejectTarget !== null}
        onClose={() => setRejectTarget(null)}
        title={t("approvals.rejectTitle")}
        footer={
          <div className="flex justify-end gap-2">
            <Button variant="ghost" size="sm" onClick={() => setRejectTarget(null)}>
              {t("common.cancel")}
            </Button>
            <Button
              variant="danger"
              size="sm"
              disabled={!rejectReason.trim() || !sessionValid}
              onClick={() => {
                const target = rejectTarget;
                if (!target) return;
                const reason = rejectReason.trim();
                setRejectTarget(null);
                setRejectReason("");
                runAction(target.requestId, () =>
                  rejectWithdrawal(target.requestId, reason, session?.sessionId ?? ""),
                );
              }}
            >
              {t("approvals.reject")}
            </Button>
          </div>
        }
      >
        {rejectTarget && (
          <div className="space-y-3">
            <p className="text-sm text-fg-2">
              {t("approvals.rejectFor", {
                amount: String(rejectTarget.amount),
                currency: rejectTarget.currency,
              })}
            </p>
            <textarea
              value={rejectReason}
              onChange={(e) => setRejectReason(e.target.value)}
              rows={3}
              placeholder={t("approvals.rejectReasonPlaceholder")}
              className="w-full bg-surface-2 border border-border-strong rounded-md px-3 py-2 text-sm text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus resize-y"
            />
            <p className="text-xs text-muted">{t("approvals.rejectReasonHint")}</p>
          </div>
        )}
      </Modal>

      {/* === 人工核对裁决弹窗（executed=true 需 txHash；false 需 note）=== */}
      <Modal
        open={reconcileTarget !== null}
        onClose={() => setReconcileTarget(null)}
        title={
          reconcileTarget?.executed
            ? t("approvals.reconcileExecutedTitle")
            : t("approvals.reconcileNotExecutedTitle")
        }
        footer={
          <div className="flex justify-end gap-2">
            <Button variant="ghost" size="sm" onClick={() => setReconcileTarget(null)}>
              {t("common.cancel")}
            </Button>
            <Button
              variant={reconcileTarget?.executed ? "primary" : "danger"}
              size="sm"
              disabled={
                !sessionValid ||
                !(reconcileTarget?.executed ? reconcileTxHash.trim() : reconcileNote.trim())
              }
              onClick={submitReconcile}
            >
              {t("approvals.reconcileSubmit")}
            </Button>
          </div>
        }
      >
        {reconcileTarget && (
          <div className="space-y-3">
            <p className="text-sm text-fg-2 break-all">
              {t("approvals.reconcileFor", {
                amount: String(reconcileTarget.item.amount),
                currency: reconcileTarget.item.currency,
                id: reconcileTarget.item.requestId,
              })}
            </p>
            {reconcileTarget.executed ? (
              <div>
                <label htmlFor="reconcile-tx-hash" className="block text-xs mb-1">
                  {t("approvals.reconcileTxHash")}
                </label>
                <input
                  id="reconcile-tx-hash"
                  value={reconcileTxHash}
                  onChange={(e) => setReconcileTxHash(e.target.value)}
                  placeholder={t("approvals.reconcileTxHashPlaceholder")}
                  className="w-full bg-surface-2 border border-border-strong rounded-md px-3 py-2 text-sm font-mono text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus"
                />
                <p className="text-xs text-muted mt-1">{t("approvals.reconcileTxHashHint")}</p>
              </div>
            ) : (
              <div>
                <label htmlFor="reconcile-note" className="block text-xs mb-1">
                  {t("approvals.reconcileNote")}
                </label>
                <textarea
                  id="reconcile-note"
                  value={reconcileNote}
                  onChange={(e) => setReconcileNote(e.target.value)}
                  rows={3}
                  placeholder={t("approvals.reconcileNotePlaceholder")}
                  className="w-full bg-surface-2 border border-border-strong rounded-md px-3 py-2 text-sm text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus resize-y"
                />
                <p className="text-xs text-muted mt-1">{t("approvals.reconcileNoteHint")}</p>
              </div>
            )}
          </div>
        )}
      </Modal>
    </div>
  );
};

type ErrorKind = "auth" | "network" | null;

interface ErrorState {
  kind: ErrorKind;
  message: string;
}

export default WithdrawalApprovalsPage;
