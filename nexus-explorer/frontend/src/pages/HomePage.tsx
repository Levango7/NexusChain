import React, { useState, useEffect, useCallback, useRef } from "react";
import { useNavigate, Link } from "react-router-dom";
import {
  Search,
  Settings as SettingsIcon,
  GitBranch,
  FileCode2,
  ArrowLeftRight,
  Wallet,
  Coins,
  ClipboardList,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { api } from "../api/client";
import type { BlockInfo, TransactionInfo, ChainStatus } from "../types";
import { ErrorState, Loading } from "../components/ui";
import { displayErrorMessage } from "../utils/displayError";
import { formatNumber } from "../utils/format";
import { formatRelativeTime } from "../utils/time";
import { useHeadStream } from "../hooks/useHeadStream";
import { PageHeader } from "../components/layout/PageHeader";

/**
 * HomePage — 区块浏览器首页。
 *
 * 设计契约修复：
 *   - 颜色全部走 design tokens（bg / surface / fg / muted / accent / success）
 *   - 间距统一 max-w-6xl + px-4 + py-* 4 倍数
 *   - 圆角统一 rounded-md / rounded-lg
 *   - 内联 SVG 搜索图标替换为 lucide-react <Search />
 *   - Loading 文案替换为 <Loading /> 组件
 */
const HomePage: React.FC = () => {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const [blocks, setBlocks] = useState<BlockInfo[]>([]);
  const [transactions, setTransactions] = useState<TransactionInfo[]>([]);
  const [status, setStatus] = useState<ChainStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");
  // 轮询竞态守卫（质量审查 2026-09-10）：10s 轮询的慢响应（>10s）完成时
  // 会用旧数据覆盖新一轮已渲染的新数据。请求序号保证只有最新一轮响应
  // 才更新 state。
  const fetchSeq = useRef(0);
  // 桶 A6：链头 SSE 通道。健康时由 head 事件驱动列表刷新并跳过 10s 轮询；
  // 断开时 connected=false，useEffect 自动回退到原轮询形态。
  const { head, connected: sseHealthy } = useHeadStream();
  // 只在链头高度变化时刷列表（init 事件/重复同高事件不触发）
  const lastRefreshHeight = useRef<number | null>(null);

  const fetchData = useCallback(async () => {
    const seq = ++fetchSeq.current;
    try {
      const [b, t, s] = await Promise.all([
        api.getBlocks(10),
        api.getTransactions(10),
        api.getStatus().catch((err) => {
          console.error("API请求失败:", err);
          return null;
        }),
      ]);
      if (seq !== fetchSeq.current) {
        // 旧响应晚到：本轮已被新一轮取代，丢弃防止覆盖新数据
        return;
      }
      setBlocks(b);
      setTransactions(t);
      if (s) setStatus(s);
      // 成功后清除之前的错误提示
      setError(null);
    } catch (err) {
      if (seq !== fetchSeq.current) {
        return;
      }
      setBlocks([]);
      setTransactions([]);
      // 旧实现静默吞掉错误，用户看不到任何反馈；现在显式设置错误状态供 UI 展示
      // 经 displayErrorMessage 映射：服务端文案优先，否则 i18n（审计 B5 —— 原写法
      // 的 t() 兜底对 Error 实例永远不可达，中文界面会冒出 "Failed to fetch"）
      setError(displayErrorMessage(err, t, "common.unknownError"));
    } finally {
      if (seq === fetchSeq.current) {
        setLoading(false);
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 桶 A6：SSE head 事件驱动刷新——高度变化才拉列表，且仅当 SSE 通路健康
  useEffect(() => {
    if (!sseHealthy || head === null) return;
    if (lastRefreshHeight.current === head.height) return;
    lastRefreshHeight.current = head.height;
    fetchData();
  }, [head, sseHealthy, fetchData]);

  useEffect(() => {
    fetchData();
    // 审计 B6：失败时不要把 10s 高频轮询一直保持 —— 对不可达的后端每轮打 3 个
    // 端点持续施压，对用户却毫无收益。进入错误态后退避到 60s，恢复后自动回 10s。
    // （client.ts 自己的注释也点过「10s 轮询会堆积请求」，当时只补了 8s 超时。）
    // 桶 A6（2026-11-17）：SSE 通路健康时跳过整轮拉取（head 事件已带最新高度，
    // 区块/交易列表由 SSE 回调触发刷新），只保留 status 轻探针确认节点活着。
    // SSE 断开时回到原 10s/60s 轮询形态，页面行为与 A6 之前完全一致。
    if (sseHealthy) {
      api.getStatus().catch(() => null);
      return;
    }
    const intervalMs = error ? 60_000 : 10_000;
    const iv = setInterval(fetchData, intervalMs);
    return () => clearInterval(iv);
  }, [fetchData, error, sseHealthy]);

  const handleSearch = (e: React.FormEvent) => {
    e.preventDefault();
    const q = searchQuery.trim();
    if (!q) return;
    if (/^\d+$/.test(q)) navigate(`/block/${q}`);
    else if (q.length === 64) navigate(`/tx/${q}`);
    else navigate(`/address/${q}`);
  };

  const formatTime = (ts: number) => formatRelativeTime(ts, i18n.language);
  // SSE 通路健康不等于链仍在出块。只有拿到最近 60s 内的链头才宣称实时；
  // 无块数据或链头陈旧时显示非实时，避免「28 天前的块 + 绿色 Live」。
  const headAgeSeconds = blocks[0] ? Math.floor(Date.now() / 1000) - blocks[0].timestamp : null;
  const chainLive = headAgeSeconds !== null && headAgeSeconds <= 60;

  return (
    <div className="min-h-screen bg-bg text-fg">
      <PageHeader maxWidth="max-w-6xl" innerClassName="justify-between">
        <div
          className="flex items-center gap-2 cursor-pointer"
          role="button"
          tabIndex={0}
          onClick={() => navigate("/")}
          onKeyDown={(e) => {
            if (e.key === "Enter" || e.key === " ") {
              e.preventDefault();
              navigate("/");
            }
          }}
        >
          <span className="text-lg font-bold text-accent">NexusChain</span>
          <span className="text-xs text-muted font-mono">Explorer</span>
        </div>
        {/* 移动视口实测：8 个导航图标在 390px 下会超出页头 22px；
            hidden sm:inline 只藏文字不藏图标。允许换行而非隐藏入口，桌面布局不变。 */}
        <div className="flex items-center gap-4 flex-wrap justify-end">
          {status && (
            // 响应式补丁（质量审查 B6）：窄屏隐藏链状态细节（sm:）防挤压 logo 区。
            //
            // 2026-09-16 审查修复：
            //  - status.height → status.latestHeight（后端 doGetNodeStatus 输出
            //    latestHeight；此前读 height 恒为 undefined，toLocaleString()
            //    抛 TypeError 导致整页被 ErrorBoundary 替换）
            //  - 移除 peers 展示：core 侧 peers 为桩值（恒 0），展示它等同于
            //    展示假数据；待 core 暴露真实运行态后再加回
            <div className="flex items-center gap-4 text-xs text-fg-2">
              <span className="hidden sm:inline">
                {t("home.height")}:{" "}
                <span className="text-fg font-mono">
                  {/* 显式传 i18n.language：裸 toLocaleString() 走运行环境默认 locale，
                      中文界面可能按 en-US 分组（数字格式与界面语言不一致） */}
                  {formatNumber(status.latestHeight, i18n.language)}
                </span>
              </span>
              <span className="flex items-center gap-1" role="status">
                <span
                  className={`w-1.5 h-1.5 rounded-full ${
                    chainLive ? "bg-success animate-pulse" : "bg-warn"
                  }`}
                />
                {t(chainLive ? "home.live" : "home.stale")}
              </span>
            </div>
          )}
          <Link
            to="/orchestration"
            aria-label={t("nav.orchestration")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <GitBranch size={16} />
            <span className="hidden sm:inline">{t("nav.orchestration")}</span>
          </Link>
          <Link
            to="/contracts"
            aria-label={t("nav.contracts")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <FileCode2 size={16} />
            <span className="hidden sm:inline">{t("nav.contracts")}</span>
          </Link>
          <Link
            to="/crosschain"
            aria-label={t("nav.crosschain")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <ArrowLeftRight size={16} />
            <span className="hidden sm:inline">{t("nav.crosschain")}</span>
          </Link>
          <Link
            to="/wallet/approvals"
            aria-label={t("nav.approvals")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <Wallet size={16} />
            <span className="hidden sm:inline">{t("nav.approvals")}</span>
          </Link>
          <Link
            to="/wallet/manual-payouts"
            aria-label={t("nav.manualPayouts")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <ClipboardList size={16} />
            <span className="hidden sm:inline">{t("nav.manualPayouts")}</span>
          </Link>
          <Link
            to="/fund"
            aria-label={t("nav.fund")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <Coins size={16} />
            <span className="hidden sm:inline">{t("nav.fund")}</span>
          </Link>
          <Link
            to="/settings"
            aria-label={t("home.settings")}
            className="flex items-center gap-1 text-muted hover:text-accent text-xs transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <SettingsIcon size={16} />
            <span className="hidden sm:inline">{t("nav.settings")}</span>
          </Link>
        </div>
      </PageHeader>

      <div className="max-w-6xl mx-auto px-4 pt-8 pb-4">
        <form onSubmit={handleSearch} className="relative">
          <input
            type="text"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder={t("home.searchPlaceholder")}
            aria-label={t("home.searchAriaLabel")}
            className="w-full bg-surface border border-border-strong rounded-md px-4 py-3 text-sm text-fg placeholder-muted focus:outline-none focus:border-accent focus:ring-1 focus:ring-accent/30 transition-colors duration-base ease-standard"
          />
          <button
            type="submit"
            aria-label={t("common.search")}
            className="absolute right-3 top-1/2 -translate-y-1/2 text-muted hover:text-accent transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
          >
            <Search size={20} />
          </button>
        </form>
      </div>

      {/* 错误提示：显式展示 + 重试入口（审计 B7 —— 此前整页 0 个按钮，
          用户既不能重试也没有离开的出口）。onRetry 先置 loading 给出即时反馈，
          再复用已有的 fetchData，不另造一套取数逻辑。 */}
      {error && !loading && (
        <div className="max-w-6xl mx-auto px-4 mb-4">
          <ErrorState
            message={error}
            onRetry={() => {
              setLoading(true);
              void fetchData();
            }}
          />
        </div>
      )}

      <main className="max-w-6xl mx-auto px-4 py-4 grid grid-cols-1 lg:grid-cols-2 gap-6">
        <section>
          <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-wide mb-3">
            {t("home.latestBlocks")}
          </h2>
          <div className="space-y-2">
            {loading && (
              <div className="py-8 flex justify-center">
                <Loading label={t("common.loading")} />
              </div>
            )}
            {!loading && blocks.length === 0 && !error && (
              <p className="py-6 text-center text-sm text-muted">{t("home.emptyBlocks")}</p>
            )}
            {blocks.map((block) => (
              <div
                key={block.height}
                role="button"
                tabIndex={0}
                onClick={() => navigate(`/block/${block.height}`)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    navigate(`/block/${block.height}`);
                  }
                }}
                className="bg-surface border border-border rounded-lg px-4 py-3 cursor-pointer hover:border-accent hover:bg-surface-2 transition-colors duration-base ease-standard group focus:outline-none focus-visible:shadow-focus"
              >
                <div className="flex items-center justify-between">
                  <span className="text-accent font-mono text-sm group-hover:text-accent-hover">
                    #{block.height}
                  </span>
                  <span className="text-xs text-muted">{formatTime(block.timestamp)}</span>
                </div>
                <div className="flex items-center justify-between mt-1">
                  <span className="text-xs text-muted font-mono truncate max-w-[45%] sm:max-w-[220px]">
                    {block.hash}
                  </span>
                  <span className="text-xs text-fg-2">
                    {block.txCount} {t("home.txns")}
                  </span>
                </div>
              </div>
            ))}
          </div>
        </section>

        <section>
          <h2 className="text-sm font-semibold text-fg-2 uppercase tracking-wide mb-3">
            {t("home.latestTransactions")}
          </h2>
          <div className="space-y-2">
            {loading && (
              <div className="py-8 flex justify-center">
                <Loading label={t("common.loading")} />
              </div>
            )}
            {!loading && transactions.length === 0 && !error && (
              <p className="py-6 text-center text-sm text-muted">{t("home.emptyTxs")}</p>
            )}
            {transactions.map((tx) => (
              <div
                key={tx.txHash}
                role="button"
                tabIndex={0}
                onClick={() => navigate(`/tx/${tx.txHash}`)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    navigate(`/tx/${tx.txHash}`);
                  }
                }}
                className="bg-surface border border-border rounded-lg px-4 py-3 cursor-pointer hover:border-accent hover:bg-surface-2 transition-colors duration-base ease-standard group focus:outline-none focus-visible:shadow-focus"
              >
                <div className="flex items-center justify-between">
                  <span className="text-accent font-mono text-xs group-hover:text-accent-hover truncate max-w-[40%] sm:max-w-[200px]">
                    {tx.txHash}
                  </span>
                  <span className="text-xs text-muted">{formatTime(tx.timestamp)}</span>
                </div>
                <div className="flex items-center justify-between mt-1">
                  <span className="text-xs text-muted">
                    {tx.from.slice(0, 8)}... → {tx.to.slice(0, 8)}...
                  </span>
                  <span className="text-xs font-medium text-success">{tx.amount} NEX</span>
                </div>
              </div>
            ))}
          </div>
        </section>
      </main>

      <footer className="border-t border-border mt-8">
        <div className="max-w-6xl mx-auto px-4 py-6 text-center text-xs text-muted">
          {t("home.footer")}
        </div>
      </footer>
    </div>
  );
};

export default HomePage;
