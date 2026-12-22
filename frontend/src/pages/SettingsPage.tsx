import { useState, type FormEvent } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import QRCode from "qrcode";
import {
  Check,
  Copy,
  KeyRound,
  LogOut,
  Plus,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  Smartphone,
  Trash2,
} from "lucide-react";
import { api } from "../lib/api";
import type { TotpDeviceOut, TotpSetupResponse } from "../lib/types";
import { useAuth } from "../context/AuthContext";
import { useToast } from "../context/ToastContext";
import { Modal } from "../components/Modal";
import { THEME_OPTIONS } from "../components/ThemeToggle";
import { useTheme } from "../context/ThemeContext";

function formatDateTime(iso: string | null): string {
  if (!iso) return "Never";
  try {
    return new Date(iso).toLocaleString();
  } catch {
    return iso;
  }
}

const THEME_DESCRIPTIONS = {
  system: "Match device",
  light: "Always light",
  dark: "Always dark",
} as const;

function AppearanceSection() {
  const { theme, resolvedTheme, setTheme } = useTheme();
  return (
    <section
      aria-labelledby="appearance-heading"
      className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#E7E5E4] pb-4">
        <div>
          <h2 id="appearance-heading" className="font-serif text-lg font-semibold text-[#1E293B]">
            Appearance
          </h2>
          <p className="mt-0.5 text-sm text-[#64748B]">
            Choose how TallyZero looks on this device. Your choice is remembered in this browser.
          </p>
        </div>
        <span className="rounded-full border border-[#E7E5E4] bg-[#FAF9F6] px-2.5 py-1 text-xs text-[#64748B]">
          Showing <strong className="text-[#1E293B]">{resolvedTheme === "dark" ? "Dark" : "Light"}</strong>
          {theme === "system" ? " (from device)" : ""}
        </span>
      </div>
      <div role="radiogroup" aria-labelledby="appearance-heading" className="mt-4 grid grid-cols-1 gap-3 sm:grid-cols-3">
        {THEME_OPTIONS.map(({ value, label, icon: Icon }) => {
          const active = theme === value;
          return (
            <button
              key={value}
              type="button"
              role="radio"
              aria-checked={active}
              onClick={() => setTheme(value)}
              className={`flex items-center gap-3 rounded-xl border p-4 text-left transition-colors ${
                active
                  ? "border-[#0F766E] bg-[#F0FDFA]"
                  : "border-[#E7E5E4] bg-white hover:bg-[#FAF9F6]"
              }`}
            >
              <span
                className={`flex h-9 w-9 shrink-0 items-center justify-center rounded-lg ${
                  active ? "bg-[#0F766E] text-white" : "bg-[#FAF9F6] text-[#64748B]"
                }`}
              >
                <Icon className="h-4 w-4" aria-hidden="true" />
              </span>
              <span>
                <span className="block text-sm font-medium text-[#1E293B]">
                  {value === "system" ? "System" : label}
                </span>
                <span className="block text-xs text-[#64748B]">{THEME_DESCRIPTIONS[value]}</span>
              </span>
            </button>
          );
        })}
      </div>
    </section>
  );
}

export function SettingsPage() {
  const { user, logoutAll, refreshUser } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  // Add Authenticator modal state
  const [addOpen, setAddOpen] = useState(false);
  const [newLabel, setNewLabel] = useState("");
  const [setupData, setSetupData] = useState<TotpSetupResponse | null>(null);
  const [qrDataUrl, setQrDataUrl] = useState<string | null>(null);
  const [verifyCode, setVerifyCode] = useState("");
  const [recoveryCodes, setRecoveryCodes] = useState<string[] | null>(null);
  const [copiedSecret, setCopiedSecret] = useState(false);
  const [copiedCodes, setCopiedCodes] = useState(false);

  // Remove device modal
  const [removingDevice, setRemovingDevice] = useState<TotpDeviceOut | null>(null);
  const [removePassword, setRemovePassword] = useState("");

  // Regenerate recovery codes modal
  const [regenOpen, setRegenOpen] = useState(false);
  const [regenPassword, setRegenPassword] = useState("");
  const [regenCode, setRegenCode] = useState("");

  // Disable 2FA modal
  const [disableOpen, setDisableOpen] = useState(false);
  const [disablePassword, setDisablePassword] = useState("");
  const [disableCode, setDisableCode] = useState("");

  const [busy, setBusy] = useState(false);

  const devicesQuery = useQuery({
    queryKey: ["auth", "2fa-devices"],
    queryFn: () => api.listTotpDevices(),
  });

  const sessionsQuery = useQuery({
    queryKey: ["auth", "sessions"],
    queryFn: () => api.listSessions(),
  });

  const refreshSecurity = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["auth", "2fa-devices"] }),
      queryClient.invalidateQueries({ queryKey: ["auth", "sessions"] }),
      refreshUser(),
    ]);
  };

  const startAddAuthenticator = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    try {
      const label = newLabel.trim() || "Authenticator";
      const res = await api.setupTotp(label);
      const dataUrl = await QRCode.toDataURL(res.otpauth_uri, {
        width: 220,
        margin: 2,
        color: { dark: "#1E293B", light: "#FFFFFF" },
      });
      setSetupData(res);
      setQrDataUrl(dataUrl);
      setVerifyCode("");
    } catch (err) {
      pushToast("error", "Could not start authenticator setup", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const confirmAddAuthenticator = async (e: FormEvent) => {
    e.preventDefault();
    if (!setupData) return;
    setBusy(true);
    try {
      const res = await api.enableTotp(verifyCode.trim(), setupData.device_id);
      pushToast("success", `Added authenticator "${res.label}"`);
      setAddOpen(false);
      setSetupData(null);
      setQrDataUrl(null);
      setNewLabel("");
      setVerifyCode("");
      if (res.recovery_codes.length > 0) {
        setRecoveryCodes(res.recovery_codes);
      }
      await refreshSecurity();
    } catch (err) {
      pushToast("error", "Verification failed", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const handleRemoveDevice = async (e: FormEvent) => {
    e.preventDefault();
    if (!removingDevice) return;
    setBusy(true);
    try {
      const res = await api.removeTotpDevice(removingDevice.id, removePassword);
      pushToast("info", res.detail);
      setRemovingDevice(null);
      setRemovePassword("");
      await refreshSecurity();
    } catch (err) {
      pushToast("error", "Could not remove authenticator", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const handleRegenerateCodes = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    try {
      const res = await api.regenerateRecoveryCodes(regenPassword, regenCode.trim());
      setRegenOpen(false);
      setRegenPassword("");
      setRegenCode("");
      setRecoveryCodes(res.recovery_codes);
      pushToast("success", "Generated 10 fresh recovery codes");
      await refreshSecurity();
    } catch (err) {
      pushToast("error", "Could not regenerate recovery codes", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const handleDisable2fa = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    try {
      await api.disableTotp(disablePassword, disableCode.trim());
      setDisableOpen(false);
      setDisablePassword("");
      setDisableCode("");
      pushToast("info", "Two-factor authentication disabled");
      await refreshSecurity();
    } catch (err) {
      pushToast("error", "Could not disable 2FA", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const handleRevokeSession = async (familyId: string, isCurrent: boolean) => {
    try {
      await api.revokeSession(familyId);
      if (isCurrent) {
        navigate("/login", { replace: true });
      } else {
        pushToast("info", "Signed out device");
        await queryClient.invalidateQueries({ queryKey: ["auth", "sessions"] });
      }
    } catch (err) {
      pushToast("error", "Could not sign out device", err instanceof Error ? err.message : undefined);
    }
  };

  const handleLogoutAll = async () => {
    if (!window.confirm("Sign out all devices (including your spouse's phone and this browser)?")) {
      return;
    }
    await logoutAll();
    navigate("/login", { replace: true });
  };

  const totp = devicesQuery.data;
  const sessions = sessionsQuery.data ?? [];

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
          Settings &amp; Security
        </h1>
        <p className="text-sm text-[#64748B]">
          Signed in as <strong className="text-[#1E293B]">{user?.email}</strong>. Manage appearance, household
          authenticators and active sessions.
        </p>
      </div>

      {/* Appearance */}
      <AppearanceSection />

      {/* Two-Factor Authenticators */}
      <section className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
        <div className="flex flex-wrap items-start justify-between gap-4 border-b border-[#E7E5E4] pb-4">
          <div className="flex items-start gap-3">
            <div
              className={`mt-0.5 rounded-xl p-2 ${
                totp?.totp_enabled
                  ? "bg-[#F0FDFA] text-[#0F766E]"
                  : "bg-[#FFF7ED] text-[#C2410C]"
              }`}
            >
              {totp?.totp_enabled ? (
                <ShieldCheck className="h-5 w-5" />
              ) : (
                <ShieldAlert className="h-5 w-5" />
              )}
            </div>
            <div>
              <h2 className="font-serif text-lg font-semibold text-[#1E293B]">
                Two-Factor Authenticators
              </h2>
              <p className="mt-0.5 text-sm text-[#64748B]">
                Add an authenticator app for each household member (for example, &ldquo;Alex&apos;s
                Phone&rdquo; and &ldquo;Wife&apos;s Phone&rdquo;) so nobody is ever locked out.
              </p>
              {totp?.totp_enabled && (
                <p className="mt-1.5 text-xs font-medium text-[#0F766E]">
                  2FA enabled · {totp.recovery_codes_remaining} unused recovery code(s) remaining
                </p>
              )}
            </div>
          </div>

          <div className="flex flex-wrap gap-2">
            <button
              type="button"
              onClick={() => {
                setNewLabel("");
                setSetupData(null);
                setQrDataUrl(null);
                setAddOpen(true);
              }}
              className="inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155]"
            >
              <Plus className="h-4 w-4" />
              Add Authenticator
            </button>
            {totp?.totp_enabled && (
              <>
                <button
                  type="button"
                  onClick={() => setRegenOpen(true)}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-xs font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
                >
                  <RefreshCw className="h-3.5 w-3.5" />
                  Regenerate Recovery Codes
                </button>
                <button
                  type="button"
                  onClick={() => setDisableOpen(true)}
                  className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3 py-2 text-xs font-medium text-[#B91C1C] hover:bg-[#FEE2E2]"
                >
                  Disable 2FA
                </button>
              </>
            )}
          </div>
        </div>

        <div className="mt-4 divide-y divide-[#E7E5E4]">
          {devicesQuery.isLoading ? (
            <p className="py-6 text-center text-sm text-[#64748B]">Loading authenticators…</p>
          ) : !totp || totp.devices.length === 0 ? (
            <p className="py-6 text-center text-sm text-[#64748B]">
              No authenticators enrolled yet. Click &ldquo;Add Authenticator&rdquo; to protect your
              account with TOTP 2FA.
            </p>
          ) : (
            totp.devices.map((dev) => {
              const isLast = totp.devices.length <= 1;
              return (
                <div
                  key={dev.id}
                  className="flex flex-wrap items-center justify-between gap-3 py-3.5"
                >
                  <div className="flex items-center gap-3">
                    <KeyRound className="h-4 w-4 text-[#0F766E]" />
                    <div>
                      <p className="font-medium text-[#1E293B]">{dev.label}</p>
                      <p className="text-xs text-[#64748B]">
                        Added {formatDateTime(dev.created_at)} · Last used{" "}
                        {formatDateTime(dev.last_used_at)}
                      </p>
                    </div>
                  </div>
                  <button
                    type="button"
                    disabled={isLast}
                    onClick={() => {
                      setRemovingDevice(dev);
                      setRemovePassword("");
                    }}
                    title={
                      isLast
                        ? "Cannot remove the last authenticator — use Disable 2FA instead"
                        : "Remove authenticator"
                    }
                    className="inline-flex items-center gap-1 rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-xs font-medium text-[#B91C1C] hover:bg-[#FEF2F2] disabled:cursor-not-allowed disabled:opacity-40"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                    Remove
                  </button>
                </div>
              );
            })
          )}
        </div>
      </section>

      {/* Signed-In Devices */}
      <section className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#E7E5E4] pb-4">
          <div>
            <h2 className="font-serif text-lg font-semibold text-[#1E293B]">Signed-In Devices</h2>
            <p className="mt-0.5 text-sm text-[#64748B]">
              Signing out one device never interrupts your spouse&apos;s active session.
            </p>
          </div>
          <button
            type="button"
            onClick={() => void handleLogoutAll()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3 py-2 text-xs font-medium text-[#B91C1C] hover:bg-[#FEE2E2]"
          >
            <LogOut className="h-3.5 w-3.5" />
            Sign Out Everywhere
          </button>
        </div>

        <div className="mt-4 divide-y divide-[#E7E5E4]">
          {sessionsQuery.isLoading ? (
            <p className="py-6 text-center text-sm text-[#64748B]">Loading sessions…</p>
          ) : (
            sessions.map((s) => (
              <div
                key={s.family_id}
                className="flex flex-wrap items-center justify-between gap-3 py-3.5"
              >
                <div className="flex items-start gap-3">
                  <Smartphone className="mt-0.5 h-4 w-4 text-[#64748B]" />
                  <div>
                    <div className="flex items-center gap-2">
                      <span className="font-medium text-[#1E293B]">
                        {s.device_label || "Unnamed Device"}
                      </span>
                      {s.current && (
                        <span className="rounded-full bg-[#F0FDFA] px-2 py-0.5 text-[11px] font-semibold text-[#0F766E]">
                          This device
                        </span>
                      )}
                    </div>
                    <p className="mt-0.5 text-xs text-[#64748B]">
                      Last active {formatDateTime(s.last_used_at)} · Signed in{" "}
                      {formatDateTime(s.created_at)}
                    </p>
                  </div>
                </div>

                <button
                  type="button"
                  onClick={() => void handleRevokeSession(s.family_id, s.current)}
                  className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-xs font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
                >
                  Sign Out Device
                </button>
              </div>
            ))
          )}
        </div>
      </section>

      {/* Add Authenticator Modal */}
      <Modal
        open={addOpen}
        onClose={() => setAddOpen(false)}
        title="Add Two-Factor Authenticator"
        subtitle="QR code is rendered 100% locally in your browser."
      >
        {!setupData ? (
          <form onSubmit={startAddAuthenticator} className="space-y-4">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">
                Authenticator Label
              </label>
              <input
                type="text"
                required
                value={newLabel}
                onChange={(e) => setNewLabel(e.target.value)}
                placeholder="e.g. Alex's Phone or Wife's Phone"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
              />
            </div>
            <div className="flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setAddOpen(false)}
                className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
              >
                Cancel
              </button>
              <button
                type="submit"
                disabled={busy}
                className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
              >
                {busy ? "Generating…" : "Generate QR Code"}
              </button>
            </div>
          </form>
        ) : (
          <form onSubmit={confirmAddAuthenticator} className="space-y-4">
            <div className="flex flex-col items-center rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4">
              {qrDataUrl && (
                <img
                  src={qrDataUrl}
                  alt="TOTP QR Code"
                  className="h-48 w-48 rounded-lg border border-[#E7E5E4] bg-white p-2"
                />
              )}
              <p className="mt-3 text-xs text-[#64748B]">
                Scan with your authenticator app, or enter this secret manually:
              </p>
              <div className="mt-1.5 flex items-center gap-2 rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5">
                <code className="font-mono text-xs font-semibold text-[#1E293B]">
                  {setupData.secret}
                </code>
                <button
                  type="button"
                  onClick={() => {
                    void navigator.clipboard.writeText(setupData.secret);
                    setCopiedSecret(true);
                    window.setTimeout(() => setCopiedSecret(false), 2000);
                  }}
                  className="text-[#64748B] hover:text-[#1E293B]"
                  title="Copy secret"
                >
                  {copiedSecret ? <Check className="h-3.5 w-3.5 text-[#0F766E]" /> : <Copy className="h-3.5 w-3.5" />}
                </button>
              </div>
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">
                Enter 6-digit code from &ldquo;{setupData.label}&rdquo;
              </label>
              <input
                type="text"
                required
                inputMode="numeric"
                autoComplete="one-time-code"
                value={verifyCode}
                onChange={(e) => setVerifyCode(e.target.value)}
                placeholder="123456"
                className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-center text-lg tracking-widest"
              />
            </div>

            <div className="flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setAddOpen(false)}
                className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
              >
                Cancel
              </button>
              <button
                type="submit"
                disabled={busy}
                className="rounded-lg bg-[#0F766E] px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
              >
                {busy ? "Activating…" : "Verify & Activate"}
              </button>
            </div>
          </form>
        )}
      </Modal>

      {/* One-Time Recovery Codes Modal */}
      <Modal
        open={Boolean(recoveryCodes)}
        onClose={() => setRecoveryCodes(null)}
        title="Save Your Recovery Codes"
        subtitle="Each code works once. These will not be shown again."
      >
        {recoveryCodes && (
          <div className="space-y-4">
            <div className="grid grid-cols-2 gap-2 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4 font-mono text-sm">
              {recoveryCodes.map((c) => (
                <div key={c} className="rounded bg-white px-2.5 py-1.5 text-center font-semibold">
                  {c}
                </div>
              ))}
            </div>
            <div className="flex justify-between gap-2">
              <button
                type="button"
                onClick={() => {
                  void navigator.clipboard.writeText(recoveryCodes.join("\n"));
                  setCopiedCodes(true);
                  window.setTimeout(() => setCopiedCodes(false), 2000);
                }}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm font-medium"
              >
                {copiedCodes ? <Check className="h-4 w-4 text-[#0F766E]" /> : <Copy className="h-4 w-4" />}
                {copiedCodes ? "Copied" : "Copy All"}
              </button>
              <button
                type="button"
                onClick={() => setRecoveryCodes(null)}
                className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white"
              >
                I&apos;ve Saved These
              </button>
            </div>
          </div>
        )}
      </Modal>

      {/* Remove Authenticator Modal */}
      <Modal
        open={Boolean(removingDevice)}
        onClose={() => setRemovingDevice(null)}
        title={`Remove "${removingDevice?.label ?? ""}"?`}
        subtitle="Confirm your account password to remove this authenticator."
      >
        <form onSubmit={handleRemoveDevice} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Account Password</label>
            <input
              type="password"
              required
              value={removePassword}
              onChange={(e) => setRemovePassword(e.target.value)}
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          <div className="flex justify-end gap-2">
            <button
              type="button"
              onClick={() => setRemovingDevice(null)}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={busy}
              className="rounded-lg bg-[#B91C1C] px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
            >
              {busy ? "Removing…" : "Remove Authenticator"}
            </button>
          </div>
        </form>
      </Modal>

      {/* Regenerate Recovery Codes Modal */}
      <Modal
        open={regenOpen}
        onClose={() => setRegenOpen(false)}
        title="Regenerate Recovery Codes"
        subtitle="This invalidates all previous unused recovery codes."
      >
        <form onSubmit={handleRegenerateCodes} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Account Password</label>
            <input
              type="password"
              required
              value={regenPassword}
              onChange={(e) => setRegenPassword(e.target.value)}
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">
              6-Digit Authenticator Code
            </label>
            <input
              type="text"
              required
              inputMode="numeric"
              value={regenCode}
              onChange={(e) => setRegenCode(e.target.value)}
              placeholder="123456"
              className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          <div className="flex justify-end gap-2">
            <button
              type="button"
              onClick={() => setRegenOpen(false)}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={busy}
              className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
            >
              {busy ? "Generating…" : "Generate 10 New Codes"}
            </button>
          </div>
        </form>
      </Modal>

      {/* Disable 2FA Modal */}
      <Modal
        open={disableOpen}
        onClose={() => setDisableOpen(false)}
        title="Disable Two-Factor Authentication"
        subtitle="Removes all enrolled authenticators and recovery codes."
      >
        <form onSubmit={handleDisable2fa} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Account Password</label>
            <input
              type="password"
              required
              value={disablePassword}
              onChange={(e) => setDisablePassword(e.target.value)}
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">
              6-Digit Code or Recovery Code
            </label>
            <input
              type="text"
              required
              value={disableCode}
              onChange={(e) => setDisableCode(e.target.value)}
              placeholder="123456 or ABCDE-FGHIJ"
              className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          <div className="flex justify-end gap-2">
            <button
              type="button"
              onClick={() => setDisableOpen(false)}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={busy}
              className="rounded-lg bg-[#B91C1C] px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
            >
              {busy ? "Disabling…" : "Disable 2FA"}
            </button>
          </div>
        </form>
      </Modal>
    </div>
  );
}
