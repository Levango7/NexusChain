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
import { Button, Badge, Loading, type BadgeTone } from "../components/ui";
import { PageHeader } from "../components/layout/PageHeader";
import {
  listPendingWithdrawals,
  getCustodyBalance,
  checkWhitelist,
  WalletApiError,
  type WithdrawalRequestDto,
  type CustodyBalanceDto,
} from "../api/wallet";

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
 * <h3>页面做四件事</h3>
 * <ol>
 *   <li>列待审批队列（`GET /withdrawal/pending`）；</li>
 *   <li>对每笔**自动核对收款地址是否在白名单**（`GET /whitelist/check`）——
 *       未加白的提现是高风险信号，必须在批准前看到；</li>
 *   <li>显示托管余额（`GET /custody/balance`）作为上下文；</li>
 *   <li>写操作按钮保留但禁用，并提示受控终端 / 统一登录路径。</li>
 * </ol>
 */
const WithdrawalApprovalsPage: React.FC = () => {
  const { t, i18n } = useTranslation();

  const [items, setItems] = useState<WithdrawalRequestDto[]>([]);
  const [balance, setBalance] = useState<CustodyBalanceDto | null>(null);
  /** 地址 → 是否在白名单；null = 尚未查/查询失败 */
  const [whitelist, setWhitelist] = useState<Record<string, boolean | null>>({});

  const [loading, setLoading] = useState(false);
  /** 手动刷新中的独立态：避免与"首轮整页 loading"耦合（首轮只允许一次整页 Spinner）。 */
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<ErrorState>({ kind: null, message: "" });

  // 请求竞态守卫：只有最新一轮响应才允许写入 state（与 OrchestrationDashboard 同构）
  const fetchSeq = useRef(0);
  const isFirstLoad = useRef(true);

  /** 把 WalletApiError 翻译成用户能理解的三类错误。 */
  const describeError = useCallback(
    (err: unknown): ErrorState => {
      if (err instanceof WalletApiError) {
        // 401 = BFF 未配置服务凭证；403 = 写操作未开放。
        // 两者都不是"用户重新粘贴 JWT"能解决的，统一指向服务端配置。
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

  const fmtTime = (v: string | null): string =>
    v ? new Date(v).toLocaleString(i18n.language) : "—";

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
        {/* === 只读提示（写操作需真实审批人身份，BE-016 落地后开放）=== */}
        <div className="mb-6 px-4 py-3 rounded-md border border-warn/60 bg-warn/10 text-warn text-sm flex items-start gap-2">
          <ShieldAlert size={16} strokeWidth={2} aria-hidden="true" className="mt-0.5 shrink-0" />
          <span>
            <strong className="font-medium">{t("approvals.readOnlyTitle")}</strong>
            <span className="block mt-0.5">{t("approvals.readOnlyHint")}</span>
          </span>
        </div>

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

            {/* === 待审批队列 === */}
            <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-caps mb-3">
              {t("approvals.pendingTitle", { n: items.length })}
            </h2>

            {items.length === 0 && <p className="text-muted text-sm">{t("approvals.noPending")}</p>}

            <div className="space-y-3">
              {items.map((it) => {
                const notWhitelisted = whitelist[it.toAddress] === false;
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
                          disabled
                          title={t("approvals.readOnlyHint")}
                        >
                          {t("approvals.approve")}
                        </Button>
                        <Button
                          variant="danger"
                          size="sm"
                          leadingIcon={<XCircle size={14} />}
                          disabled
                          title={t("approvals.readOnlyHint")}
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
                          disabled
                          title={t("approvals.readOnlyHint")}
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

      {/* 写操作（批准/拒绝/执行）在统一登录落地前不开放，故不渲染拒绝弹窗 */}
    </div>
  );
};

type ErrorKind = "auth" | "network" | null;

interface ErrorState {
  kind: ErrorKind;
  message: string;
}

export default WithdrawalApprovalsPage;
