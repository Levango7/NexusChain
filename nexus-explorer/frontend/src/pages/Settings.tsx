import React, { useState, useEffect, useCallback, useRef } from "react";
import { Link } from "react-router-dom";
import { ArrowLeft, Eye, EyeOff, CheckCircle2, AlertCircle, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useAuth } from "../auth/useAuth";
import { useTheme } from "../hooks/useTheme";
import { Button, Card, Modal } from "../components/ui";
import { PageHeader } from "../components/layout/PageHeader";

/**
 * Secret 视觉掩码：仅用于在输入框中遮蔽已存在的 secret，不参与逻辑判断。
 * 是否为占位符状态由独立的 boolean state `secretIsPlaceholder` 跟踪，
 * 避免旧实现中用户输入相同字符串 "••••••••••••••••" 被误判为占位符的碰撞问题。
 */
const SECRET_MASK = "••••••••••••••••";

/**
 * Settings — 用户凭证配置页面（P2-D3 UI 认证闭环）。
 *
 * 背景：
 *   - 旧版本将 HMAC secret 通过 VITE_NEXUS_API_SECRET 烧进 JS bundle，存在泄露风险。
 *   - AuthContext.setCredentials 此前无 UI 调用点，导致凭证无法在运行时配置。
 *
 * 修复：
 *   - 提供运行时输入 API Key / API Secret 的 UI 入口。
 *   - 凭证持久化到 localStorage（Secret 经 obfuscation 编码）。
 *   - 移除构建期 env 注入路径，secret 不再出现在 bundle 中。
 *
 * 设计契约：
 *   - 颜色全部走 design tokens（bg / surface / fg / muted / accent / success / danger）
 *   - 间距统一 max-w-4xl + px-4 + py-* 4 倍数
 *   - 圆角统一 rounded-md / rounded-lg
 *   - 图标统一 lucide-react
 */
const Settings: React.FC = () => {
  const { t } = useTranslation();

  const { apiKey, apiSecret, isAuthenticated, setCredentials, clearCredentials } = useAuth();
  const { theme, setTheme } = useTheme();

  const [keyInput, setKeyInput] = useState<string>("");
  const [secretInput, setSecretInput] = useState<string>("");
  // 独立跟踪 secret 输入框当前是否为占位符状态，避免字符串碰撞
  const [secretIsPlaceholder, setSecretIsPlaceholder] = useState<boolean>(false);
  const [showSecret, setShowSecret] = useState<boolean>(false);
  const [saved, setSaved] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);
  // 清除凭证是破坏性操作（清空后需重新输入 API Key/Secret），故加二次确认。
  const [confirmClearOpen, setConfirmClearOpen] = useState<boolean>(false);
  const savedTimerRef = useRef<number | null>(null);
  const clearSavedTimer = useCallback(() => {
    if (savedTimerRef.current !== null) {
      window.clearTimeout(savedTimerRef.current);
      savedTimerRef.current = null;
    }
  }, []);

  // 卸载后不再触碰 state；重复保存也只保留最后一次提示的定时器。
  useEffect(() => clearSavedTimer, [clearSavedTimer]);

  // 初始化输入框：显示当前已存储的凭证（apiKey 明文，secret 用占位符）
  useEffect(() => {
    setKeyInput(apiKey);
    // 已认证时 secret 用掩码占位，避免明文显示；用户重新输入才会更新
    setSecretInput(apiSecret ? SECRET_MASK : "");
    setSecretIsPlaceholder(!!apiSecret);
  }, [apiKey, apiSecret]);

  const handleSave = useCallback(
    (e: React.FormEvent) => {
      e.preventDefault();
      clearSavedTimer();
      setError(null);
      setSaved(false);

      const trimmedKey = keyInput.trim();
      // secret 若仍是占位符状态，则保留原值；否则取用户输入
      const finalSecret = secretIsPlaceholder ? apiSecret : secretInput.trim();

      if (!trimmedKey) {
        setError(t("settings.errKeyEmpty"));
        return;
      }
      if (!finalSecret) {
        setError(t("settings.errSecretEmpty"));
        return;
      }
      if (trimmedKey.length < 8) {
        setError(t("settings.errKeyLength"));
        return;
      }
      if (finalSecret.length < 16) {
        setError(t("settings.errSecretLength"));
        return;
      }

      try {
        setCredentials(trimmedKey, finalSecret);
        setSaved(true);
        // 3 秒后清除成功提示；保存句柄以便重复保存与卸载时取消。
        savedTimerRef.current = window.setTimeout(() => {
          setSaved(false);
          savedTimerRef.current = null;
        }, 3000);
      } catch (err) {
        setError(err instanceof Error ? err.message : t("settings.errSaveFailed"));
      }
    },
    [keyInput, secretInput, secretIsPlaceholder, apiSecret, setCredentials, t, clearSavedTimer],
  );

  /**
   * 实际执行清除（由确认对话框触发）。
   * 破坏性操作加二次确认：清空后必须重新输入 API Key/Secret 才能恢复认证。
   */
  const handleClearConfirmed = useCallback(() => {
    clearSavedTimer();
    clearCredentials();
    setKeyInput("");
    setSecretInput("");
    setSecretIsPlaceholder(false);
    setSaved(false);
    setError(null);
    setConfirmClearOpen(false);
  }, [clearCredentials, clearSavedTimer]);

  const handleSecretFocus = useCallback(() => {
    // 用户聚焦 secret 输入框时，若处于占位符状态则清空等待重新输入
    if (secretIsPlaceholder) {
      setSecretInput("");
      setSecretIsPlaceholder(false);
    }
  }, [secretIsPlaceholder]);

  return (
    <div className="min-h-screen bg-bg text-fg">
      <PageHeader maxWidth="max-w-4xl" innerClassName="gap-4">
        <Link
          to="/"
          className="flex items-center gap-1 text-accent hover:text-accent-hover text-sm focus:outline-none focus-visible:shadow-focus"
        >
          <ArrowLeft size={14} />
          {t("settings.back")}
        </Link>
        <h1 className="text-sm font-semibold text-fg-2">{t("settings.title")}</h1>
      </PageHeader>

      <main className="max-w-4xl mx-auto px-4 py-6 space-y-6">
        {/* 当前认证状态 */}
        <Card>
          <div className="flex items-center justify-between">
            <div>
              <h2 className="text-base font-semibold text-fg">{t("settings.authStatus")}</h2>
              <p className="text-xs text-muted mt-1">
                {isAuthenticated ? t("settings.authConfigured") : t("settings.authNotConfigured")}
              </p>
            </div>
            {isAuthenticated ? (
              <span className="flex items-center gap-1.5 text-success text-sm">
                <CheckCircle2 size={16} />
                {t("settings.authenticated")}
              </span>
            ) : (
              <span className="flex items-center gap-1.5 text-muted text-sm">
                <AlertCircle size={16} />
                {t("settings.notAuthenticated")}
              </span>
            )}
          </div>
          {apiKey && (
            <div className="mt-4 pt-4 border-t border-border-soft">
              <div className="text-xs text-muted">{t("settings.currentApiKey")}</div>
              <code className="text-sm text-fg font-mono break-all">{apiKey}</code>
            </div>
          )}
        </Card>

        {/* 主题切换（质量审查 7c，2026-09-10）：激活 tokens.css 的亮色变量集 */}
        <Card>
          <h2 className="text-base font-semibold text-fg">{t("settings.theme")}</h2>
          <div className="flex items-center gap-2 mt-3">
            <Button
              type="button"
              variant={theme === "dark" ? "primary" : "ghost"}
              size="md"
              onClick={() => setTheme("dark")}
            >
              {t("settings.themeDark")}
            </Button>
            <Button
              type="button"
              variant={theme === "light" ? "primary" : "ghost"}
              size="md"
              onClick={() => setTheme("light")}
            >
              {t("settings.themeLight")}
            </Button>
          </div>
        </Card>

        {/* 凭证输入表单 */}
        <Card>
          <h2 className="text-base font-semibold text-fg mb-1">{t("settings.credentialConfig")}</h2>
          <p className="text-xs text-muted mb-4">{t("settings.credentialHint")}</p>

          <form onSubmit={handleSave} className="space-y-4">
            {/* API Key */}
            <div>
              <label htmlFor="api-key" className="block text-xs font-medium text-fg-2 mb-1.5">
                {t("settings.apiKeyLabel")}
              </label>
              <input
                id="api-key"
                type="text"
                value={keyInput}
                onChange={(e) => setKeyInput(e.target.value)}
                placeholder={t("settings.apiKeyPlaceholder")}
                autoComplete="off"
                spellCheck={false}
                className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-fg placeholder-muted focus:outline-none focus:border-accent focus:ring-1 focus:ring-accent/30 transition-colors duration-base ease-standard font-mono"
              />
              <p className="text-xs text-muted mt-1">{t("settings.apiKeyHeader")}</p>
            </div>

            {/* API Secret */}
            <div>
              <label htmlFor="api-secret" className="block text-xs font-medium text-fg-2 mb-1.5">
                {t("settings.apiSecretLabel")}
              </label>
              <div className="relative">
                <input
                  id="api-secret"
                  type={showSecret ? "text" : "password"}
                  value={secretInput}
                  onChange={(e) => {
                    setSecretInput(e.target.value);
                    // 用户手动输入后，不再处于占位符状态
                    setSecretIsPlaceholder(false);
                  }}
                  onFocus={handleSecretFocus}
                  placeholder={t("settings.apiSecretPlaceholder")}
                  autoComplete="off"
                  spellCheck={false}
                  className="w-full bg-surface border border-border rounded-md px-3 py-2 pr-10 text-sm text-fg placeholder-muted focus:outline-none focus:border-accent focus:ring-1 focus:ring-accent/30 transition-colors duration-base ease-standard font-mono"
                />
                <button
                  type="button"
                  onClick={() => setShowSecret((v) => !v)}
                  aria-label={showSecret ? t("settings.hideSecret") : t("settings.showSecret")}
                  className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted hover:text-accent transition-colors duration-base ease-standard focus:outline-none focus-visible:shadow-focus"
                >
                  {showSecret ? <EyeOff size={16} /> : <Eye size={16} />}
                </button>
              </div>
              <p className="text-xs text-muted mt-1">{t("settings.secretHint")}</p>
            </div>

            {/* 错误提示 */}
            {error && (
              <div
                role="alert"
                className="flex items-center gap-2 text-sm text-danger bg-surface-2 border border-danger/30 rounded-md px-3 py-2"
              >
                <AlertCircle size={16} />
                {error}
              </div>
            )}

            {/* 成功提示 */}
            {saved && (
              <div
                role="status"
                className="flex items-center gap-2 text-sm text-success bg-surface-2 border border-success/30 rounded-md px-3 py-2"
              >
                <CheckCircle2 size={16} />
                {t("settings.credentialSaved")}
              </div>
            )}

            {/* 操作按钮 */}
            <div className="flex items-center gap-3 pt-2">
              <Button type="submit" variant="primary" size="md">
                {t("settings.save")}
              </Button>
              <Button
                type="button"
                variant="ghost"
                size="md"
                onClick={() => setConfirmClearOpen(true)}
                disabled={!isAuthenticated && !keyInput && !secretInput}
                leadingIcon={<Trash2 size={14} />}
              >
                {t("settings.clear")}
              </Button>
            </div>
          </form>
        </Card>

        {/* 安全说明 */}
        <Card>
          <h2 className="text-base font-semibold text-fg mb-2">{t("settings.securityTitle")}</h2>
          <ul className="text-xs text-fg-2 space-y-1.5 list-disc pl-4">
            <li>{t("settings.security1")}</li>
            <li>{t("settings.security2")}</li>
            <li>{t("settings.security3")}</li>
            <li>{t("settings.security4")}</li>
            <li>{t("settings.security5")}</li>
          </ul>
        </Card>
      </main>

      {/* 清除凭证二次确认（破坏性操作：清空后必须重新输入 API Key/Secret 才能恢复认证） */}
      <Modal
        open={confirmClearOpen}
        onClose={() => setConfirmClearOpen(false)}
        title={t("settings.confirmClearTitle")}
        maxWidth="max-w-sm"
        footer={
          <>
            <Button
              type="button"
              variant="ghost"
              size="md"
              onClick={() => setConfirmClearOpen(false)}
            >
              {t("common.cancel")}
            </Button>
            <Button type="button" variant="danger" size="md" onClick={handleClearConfirmed}>
              {t("settings.confirmClearOk")}
            </Button>
          </>
        }
      >
        <p className="text-sm text-fg-2">{t("settings.confirmClearBody")}</p>
      </Modal>
    </div>
  );
};

export default Settings;
