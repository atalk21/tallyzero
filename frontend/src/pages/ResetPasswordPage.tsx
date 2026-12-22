import { useState, type FormEvent } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { CheckCircle2 } from "lucide-react";
import { api } from "../lib/api";

export function ResetPasswordPage() {
  const [searchParams] = useSearchParams();
  const initialToken = searchParams.get("token") ?? "";

  const [mode, setMode] = useState<"request" | "confirm">(initialToken ? "confirm" : "request");
  const [email, setEmail] = useState("");
  const [token, setToken] = useState(initialToken);
  const [newPassword, setNewPassword] = useState("");
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleRequest = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    setMessage(null);
    setBusy(true);
    try {
      const res = await api.requestPasswordReset(email.trim());
      setMessage(res.detail);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not send reset request.");
    } finally {
      setBusy(false);
    }
  };

  const handleConfirm = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    setMessage(null);
    if (newPassword.length < 8) {
      setError("New password must be at least 8 characters.");
      return;
    }
    setBusy(true);
    try {
      const res = await api.confirmPasswordReset(token.trim(), newPassword);
      setMessage(res.detail);
      setNewPassword("");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not reset password.");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flex min-h-screen flex-col items-center justify-center bg-[#FAF9F6] px-4 py-12">
      <div className="w-full max-w-md rounded-2xl border border-[#E7E5E4] bg-white p-7 shadow-sm">
        <h1 className="font-serif text-2xl font-semibold text-[#1E293B]">Reset Password</h1>

        <div className="mt-4 grid grid-cols-2 gap-1 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-1 text-xs font-medium">
          <button
            type="button"
            onClick={() => {
              setMode("request");
              setError(null);
              setMessage(null);
            }}
            className={`rounded-lg py-1.5 ${mode === "request" ? "bg-[#1E293B] text-white" : "text-[#64748B]"}`}
          >
            1. Request Token
          </button>
          <button
            type="button"
            onClick={() => {
              setMode("confirm");
              setError(null);
              setMessage(null);
            }}
            className={`rounded-lg py-1.5 ${mode === "confirm" ? "bg-[#1E293B] text-white" : "text-[#64748B]"}`}
          >
            2. Set New Password
          </button>
        </div>

        {message && (
          <div className="mt-4 flex items-start gap-2 rounded-lg border border-[#99F6E4] bg-[#F0FDFA] p-3 text-sm text-[#0F766E]">
            <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0" />
            <span>{message}</span>
          </div>
        )}
        {error && (
          <div className="mt-4 rounded-lg border border-[#FECACA] bg-[#FEF2F2] p-3 text-sm text-[#B91C1C]">
            {error}
          </div>
        )}

        {mode === "request" ? (
          <form onSubmit={handleRequest} className="mt-4 space-y-4">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Account Email</label>
              <input
                type="email"
                required
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                placeholder="you@example.com"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
              />
            </div>
            <button
              type="submit"
              disabled={busy}
              className="w-full rounded-lg bg-[#1E293B] py-2.5 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
            >
              {busy ? "Sending…" : "Send Reset Instructions"}
            </button>
          </form>
        ) : (
          <form onSubmit={handleConfirm} className="mt-4 space-y-4">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Reset Token</label>
              <input
                type="text"
                required
                value={token}
                onChange={(e) => setToken(e.target.value)}
                placeholder="Paste reset token"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 font-mono text-xs"
              />
            </div>
            <div>
              <label className="block text-xs font-medium text-[#64748B]">New Password</label>
              <input
                type="password"
                required
                minLength={8}
                value={newPassword}
                onChange={(e) => setNewPassword(e.target.value)}
                placeholder="At least 8 characters"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
              />
            </div>
            <button
              type="submit"
              disabled={busy}
              className="w-full rounded-lg bg-[#1E293B] py-2.5 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
            >
              {busy ? "Updating…" : "Update Password"}
            </button>
          </form>
        )}

        <div className="mt-6 border-t border-[#E7E5E4] pt-4 text-center text-sm">
          <Link to="/login" className="font-medium text-[#1E293B] hover:underline">
            Return to Sign In
          </Link>
        </div>
      </div>
    </div>
  );
}
