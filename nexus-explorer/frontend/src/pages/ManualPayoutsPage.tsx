import React, { useCallback, useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { AlertTriangle, ArrowLeft, CheckCircle2, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, Card, Modal, Badge, Loading, type BadgeTone } from "../components/ui";
import { PageHeader } from "../components/layout/PageHeader";
import {
  DEFAULT_GATEWAY_ADMIN_BASE,
  confirmManualPayout,
  isGatewayAdminConfigured,
  listManualPayouts,
  loadGatewayAdminConnection,
  saveGatewayAdminConnection,
  ManualPayoutApiError,
  type GatewayAdminConnection,
  type ManualPayoutStatus,
  type ManualPayoutTaskDto,
} from "../api/manualPayout";

/**
 * ManualPayoutsPage — 人工打款台账 ADMIN 操作台（nexus-gateway）。
 *
 * <p>只消费 `GET/POST /api/v1/auto-withdraw/manual-payouts*`；核销只更新人工任务状态，
 * 不改账本余额（余额在自动提现认领时已扣）。JWT 只存 sessionStorage。</p>
 */
const ManualPayoutsPage: React.FC = () => {
  const { t } = useTranslation();

  const [conn, setConn] = useState<GatewayAdminConnection>(() => loadGatewayAdminConnection());
  const [draftBase, setDraftBase] = useState<string>(() => loadGatewayAdminConnection().baseUrl);
  const [draftJwt, setDraftJwt] = useState<string>("");

  const [filter, setFilter] = useState<ManualPayoutStatus>("PENDING");
  const [tasks, setTasks] = useState<ManualPayoutTaskDto[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string>("");
  const [actionError, setActionError] = useState<string>("");

  const [target, setTarget] = useState<ManualPayoutTaskDto | null>(null);
  const [bankRef, setBankRef] = useState<string>("");
  const [busy, setBusy] = useState(false);

  const fetchSeq = useRef(0);
  const configured = isGatewayAdminConfigured(conn);

  const describeError = useCallback(
    (err: unknown): string => {
      if (err instanceof ManualPayoutApiError) {
        if (err.status === 401) return t("manualPayout.authInvalid");
        if (err.status === 403) return t("manualPayout.forbidden");
        return t("manualPayout.requestFailed", { status: err.status, message: err.message });
      }
      return err instanceof Error ? err.message : t("manualPayout.unknownError");
    },
    [t],
  );

  const fetchData = useCallback(async () => {
    if (!isGatewayAdminConfigured(conn)) return;
    const seq = ++fetchSeq.current;
    setLoading(true);
    setError("");
    try {
      const out = await listManualPayouts(conn, filter);
      if (seq !== fetchSeq.current) return;
      setTasks(Array.isArray(out?.tasks) ? out.tasks : []);
    } catch (err) {
      if (seq !== fetchSeq.current) return;
      setTasks([]);
      setError(describeError(err));
    } finally {
      if (seq === fetchSeq.current) setLoading(false);
    }
  }, [conn, filter, describeError]);

  useEffect(() => {
    if (configured) void fetchData();
  }, [configured, fetchData]);

  const handleConnect = async (e: React.FormEvent) => {
    e.preventDefault();
    const next = { baseUrl: draftBase.trim() || DEFAULT_GATEWAY_ADMIN_BASE, jwt: draftJwt.trim() };
    if (!next.jwt) return;
    try {
      // 2027-01-02：JWT 交给 BFF 密封进 HttpOnly cookie（不再存 sessionStorage）；
      // 保存完成后再置 configured，避免列表请求先于 cookie 建立。
      await saveGatewayAdminConnection(next);
      setConn(next);
      setDraftJwt("");
      setError("");
    } catch (err) {
      setError(describeError(err));
    }
  };

  const handleDisconnect = async () => {
    try {
      await saveGatewayAdminConnection({ baseUrl: conn.baseUrl, jwt: "" });
    } catch {
      /* 断开失败不阻塞本地清理 */
    }
    setConn({ baseUrl: conn.baseUrl, jwt: "" });
    setTasks([]);
    setError("");
  };

  const openConfirm = (task: ManualPayoutTaskDto) => {
    setTarget(task);
    setBankRef("");
    setActionError("");
  };

  const handleConfirm = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!target || !bankRef.trim()) return;
    setBusy(true);
    setActionError("");
    try {
      await confirmManualPayout(conn, target.reference, bankRef.trim());
      setTarget(null);
      setBankRef("");
      await fetchData();
    } catch (err) {
      setActionError(describeError(err));
    } finally {
      setBusy(false);
    }
  };

  const statusTone = (status: string): BadgeTone => (status === "SETTLED" ? "success" : "warning");

  const statusLabel = (status: string) =>
    status === "SETTLED" ? t("manualPayout.settledBadge") : t("manualPayout.pendingBadge");

  const filterButton = (value: ManualPayoutStatus, key: string) => (
    <Button
      key={value}
      type="button"
      size="sm"
      variant={filter === value ? "primary" : "ghost"}
      onClick={() => setFilter(value)}
    >
      {t(key)}
    </Button>
  );

  return (
    <div className="min-h-screen bg-bg text-fg">
      <PageHeader maxWidth="max-w-6xl" innerClassName="justify-between gap-4">
        <div className="flex items-center gap-3 min-w-0">
          <Link
            to="/"
            className="flex items-center gap-1 text-accent hover:text-accent-hover text-sm shrink-0 transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <ArrowLeft size={14} aria-hidden="true" />
            {t("manualPayout.back")}
          </Link>
          <span className="text-xs text-muted font-mono truncate hidden sm:inline">
            {t("manualPayout.title")}
          </span>
        </div>
      </PageHeader>

      <main className="max-w-6xl mx-auto px-4 py-6">
        <div className="mb-4">
          <h1 className="text-lg font-semibold text-fg">{t("manualPayout.title")}</h1>
          <p className="text-xs text-muted mt-1">{t("manualPayout.subtitle")}</p>
        </div>

        {!configured && (
          <Card
            title={t("manualPayout.connectTitle")}
            subtitle={t("manualPayout.connectSubtitle")}
            className="max-w-2xl mx-auto"
          >
            <form onSubmit={handleConnect} className="space-y-4">
              <div>
                <label htmlFor="gateway-base" className="block text-xs font-medium text-fg-2 mb-1">
                  {t("manualPayout.baseUrl")}
                </label>
                <input
                  id="gateway-base"
                  type="url"
                  value={draftBase}
                  onChange={(e) => setDraftBase(e.target.value)}
                  placeholder={DEFAULT_GATEWAY_ADMIN_BASE}
                  className="w-full bg-surface-2 border border-border rounded-md px-3 py-2 text-sm font-mono text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus"
                />
              </div>
              <div>
                <label
                  htmlFor="gateway-admin-jwt"
                  className="block text-xs font-medium text-fg-2 mb-1"
                >
                  {t("manualPayout.jwt")}
                </label>
                <textarea
                  id="gateway-admin-jwt"
                  value={draftJwt}
                  onChange={(e) => setDraftJwt(e.target.value)}
                  rows={4}
                  placeholder={t("manualPayout.jwtPlaceholder")}
                  className="w-full bg-surface-2 border border-border rounded-md px-3 py-2 text-xs font-mono text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus resize-y"
                />
                <p className="text-xs text-muted mt-1">{t("manualPayout.jwtHint")}</p>
              </div>
              <div className="flex items-center gap-3">
                <Button type="submit" variant="primary" size="sm" disabled={!draftJwt.trim()}>
                  {t("manualPayout.connect")}
                </Button>
                <span className="text-xs text-muted">{t("manualPayout.sessionOnly")}</span>
              </div>
            </form>
          </Card>
        )}

        {configured && (
          <>
            <div className="flex flex-wrap items-center justify-between gap-3 mb-4">
              <div className="flex items-center gap-2">
                {filterButton("PENDING", "manualPayout.filterPending")}
                {filterButton("SETTLED", "manualPayout.filterSettled")}
                {filterButton("ALL", "manualPayout.filterAll")}
              </div>
              <div className="flex items-center gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  onClick={() => void fetchData()}
                  disabled={loading}
                >
                  <RefreshCw size={14} aria-hidden="true" />
                  {t("common.refresh")}
                </Button>
                <Button type="button" variant="ghost" size="sm" onClick={handleDisconnect}>
                  {t("manualPayout.disconnect")}
                </Button>
              </div>
            </div>

            {error && (
              <div className="mb-6 px-4 py-3 rounded-md border border-danger/60 bg-danger/10 text-danger text-sm flex items-center gap-2">
                <AlertTriangle size={16} strokeWidth={2} aria-hidden="true" />
                {error}
              </div>
            )}
            {actionError && (
              <div className="mb-6 px-4 py-3 rounded-md border border-danger/60 bg-danger/10 text-danger text-sm flex items-center gap-2">
                <AlertTriangle size={16} strokeWidth={2} aria-hidden="true" />
                {actionError}
              </div>
            )}

            {loading && (
              <div className="py-12 flex justify-center">
                <Loading label={t("common.loading")} />
              </div>
            )}

            {!loading && (
              <>
                <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-caps mb-3">
                  {t("manualPayout.listTitle", { n: tasks.length })}
                </h2>
                {tasks.length === 0 && (
                  <p className="text-muted text-sm">{t("manualPayout.empty")}</p>
                )}
                <div className="space-y-3">
                  {tasks.map((task) => (
                    <div
                      key={task.reference}
                      className="bg-surface border border-border rounded-lg px-4 py-3"
                    >
                      <div className="flex flex-wrap items-start justify-between gap-3">
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-2 flex-wrap">
                            <span className="text-base font-medium text-fg font-mono">
                              {String(task.amount)} NEX
                            </span>
                            <Badge tone={statusTone(task.status)} icon={null}>
                              {statusLabel(task.status)}
                            </Badge>
                          </div>
                          <div className="text-xs text-muted mt-1 font-mono break-all">
                            {task.reference} · {task.ticket}
                          </div>
                          <div className="text-xs text-fg-2 mt-2">
                            {t("manualPayout.accountLine", {
                              merchant: task.merchantId,
                              type: task.accountType,
                              name: task.accountName,
                              no: task.accountNoMasked,
                            })}
                          </div>
                          <div className="text-xs text-muted mt-1">
                            {t("manualPayout.createdAt", { time: task.createdAt ?? "—" })}
                            {task.status === "SETTLED" &&
                              ` · ${t("manualPayout.settledMeta", {
                                by: task.settledBy ?? "—",
                                bankRef: task.bankRef ?? "—",
                                time: task.settledAt ?? "—",
                              })}`}
                          </div>
                        </div>
                        {task.status === "PENDING" && (
                          <Button
                            type="button"
                            variant="primary"
                            size="sm"
                            onClick={() => openConfirm(task)}
                            disabled={busy}
                          >
                            <CheckCircle2 size={14} aria-hidden="true" />
                            {t("manualPayout.confirm")}
                          </Button>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
              </>
            )}
          </>
        )}

        <Modal
          open={target !== null}
          onClose={() => {
            if (!busy) setTarget(null);
          }}
          title={t("manualPayout.confirmTitle")}
        >
          {target && (
            <form onSubmit={handleConfirm} className="space-y-4">
              <p className="text-sm text-fg-2">
                {t("manualPayout.confirmFor", {
                  amount: String(target.amount),
                  name: target.accountName,
                  no: target.accountNoMasked,
                })}
              </p>
              <div>
                <label htmlFor="bank-ref" className="block text-xs font-medium text-fg-2 mb-1">
                  {t("manualPayout.bankRef")}
                </label>
                <input
                  id="bank-ref"
                  value={bankRef}
                  onChange={(e) => setBankRef(e.target.value)}
                  placeholder={t("manualPayout.bankRefPlaceholder")}
                  className="w-full bg-surface-2 border border-border rounded-md px-3 py-2 text-sm font-mono text-fg placeholder:text-muted focus:outline-none focus-visible:shadow-focus"
                  autoFocus
                />
                <p className="text-xs text-muted mt-1">{t("manualPayout.confirmHint")}</p>
              </div>
              <div className="flex items-center justify-end gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  onClick={() => setTarget(null)}
                  disabled={busy}
                >
                  {t("common.cancel")}
                </Button>
                <Button
                  type="submit"
                  variant="primary"
                  size="sm"
                  disabled={busy || !bankRef.trim()}
                >
                  {t("manualPayout.confirm")}
                </Button>
              </div>
            </form>
          )}
        </Modal>
      </main>
    </div>
  );
};

export default ManualPayoutsPage;
