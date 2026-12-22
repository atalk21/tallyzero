import { useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router-dom";
import { ArrowRight, KeyRound, Lock, Mail, Smartphone } from "lucide-react";
import { useAuth } from "../context/AuthContext";
import { defaultDeviceLabel } from "../lib/api";

export function LoginPage() {
  const { login, verifyMfa } = useAuth();
  const navigate = useNavigate();

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [deviceLabel, setDeviceLabel] = useState(() => defaultDeviceLabel());
  const [mfaToken, setMfaToken] = useState<string | null>(null);
  const [mfaCode, setMfaCode] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleLogin = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    setBusy(true);
    try {
      const res = await login(email.trim(), password, deviceLabel.trim() || undefined);
      if ("mfa_required" in res && res.mfa_required) {
        setMfaToken(res.mfa_token);
        setMfaCode("");
      } else {
        navigate("/", { replace: true });
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not sign in.");
    } finally {
      setBusy(false);
    }
  };

  const handleVerifyMfa = async (e: FormEvent) => {
    e.preventDefault();
    if (!mfaToken) return;
    setError(null);
    setBusy(true);
    try {
      await verifyMfa(mfaToken, mfaCode.trim(), deviceLabel.trim() || undefined);
      navigate("/", { replace: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : "Invalid verification code.");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flex min-h-screen flex-col items-center justify-center bg-[#FAF9F6] px-4 py-12">
      <div className="w-full max-w-md">
        <div className="mb-8 text-center">
          <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl bg-[#1E293B] font-serif text-2xl font-bold text-[#FAF9F6] shadow-sm">
            0
          </div>
          <h1 className="mt-4 font-serif text-3xl font-semibold tracking-tight text-[#1E293B]">
            TallyZero
          </h1>
          <p className="mt-1.5 text-sm text-[#64748B]">
            Every dollar assigned a job, balanced to $0.00.
          </p>
        </div>

        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-7 shadow-sm">
          {!mfaToken ? (
            <form onSubmit={handleLogin} className="space-y-4">
              <h2 className="font-serif text-xl font-semibold text-[#1E293B]">Sign in</h2>
              {error && (
                <div className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3.5 py-2.5 text-sm text-[#B91C1C]">
                  {error}
                </div>
              )}

              <div>
                <label className="block text-xs font-medium text-[#64748B]">Email</label>
                <div className="relative mt-1">
                  <Mail className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[#64748B]" />
                  <input
                    type="email"
                    required
                    autoComplete="email"
                    value={email}
                    onChange={(e) => setEmail(e.target.value)}
                    placeholder="you@example.com"
                    className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-9 pr-3 text-sm focus:border-[#1E293B] focus:outline-none"
                  />
                </div>
              </div>

              <div>
                <div className="flex items-center justify-between">
                  <label className="block text-xs font-medium text-[#64748B]">Password</label>
                  <Link
                    to="/reset-password"
                    className="text-xs font-medium text-[#0F766E] hover:underline"
                  >
                    Forgot password?
                  </Link>
                </div>
                <div className="relative mt-1">
                  <Lock className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[#64748B]" />
                  <input
                    type="password"
                    required
                    autoComplete="current-password"
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    placeholder="••••••••"
                    className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-9 pr-3 text-sm focus:border-[#1E293B] focus:outline-none"
                  />
                </div>
              </div>

              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Device Name (shown in Security &amp; Devices)
                </label>
                <div className="relative mt-1">
                  <Smartphone className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[#64748B]" />
                  <input
                    type="text"
                    value={deviceLabel}
                    onChange={(e) => setDeviceLabel(e.target.value)}
                    placeholder="Desktop Web"
                    className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-9 pr-3 text-sm focus:border-[#1E293B] focus:outline-none"
                  />
                </div>
              </div>

              <button
                type="submit"
                disabled={busy}
                className="flex w-full items-center justify-center gap-2 rounded-lg bg-[#1E293B] px-4 py-2.5 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
              >
                {busy ? "Signing in…" : "Sign in"}
                <ArrowRight className="h-4 w-4" />
              </button>
            </form>
          ) : (
            <form onSubmit={handleVerifyMfa} className="space-y-4">
              <div className="flex items-center gap-2 text-[#0F766E]">
                <KeyRound className="h-5 w-5" />
                <h2 className="font-serif text-xl font-semibold text-[#1E293B]">
                  Two-Factor Verification
                </h2>
              </div>
              <p className="text-sm text-[#64748B]">
                Enter the 6-digit code from any enrolled authenticator app, or a single-use recovery
                code.
              </p>

              {error && (
                <div className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3.5 py-2.5 text-sm text-[#B91C1C]">
                  {error}
                </div>
              )}

              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Verification or Recovery Code
                </label>
                <input
                  type="text"
                  required
                  autoFocus
                  autoComplete="one-time-code"
                  value={mfaCode}
                  onChange={(e) => setMfaCode(e.target.value)}
                  placeholder="123456 or ABCDE-FGHIJ"
                  className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2.5 text-center text-lg tracking-widest focus:border-[#1E293B] focus:outline-none"
                />
              </div>

              <button
                type="submit"
                disabled={busy}
                className="w-full rounded-lg bg-[#0F766E] px-4 py-2.5 text-sm font-medium text-white hover:bg-[#115E59] disabled:opacity-50"
              >
                {busy ? "Verifying…" : "Verify & Sign In"}
              </button>

              <button
                type="button"
                onClick={() => {
                  setMfaToken(null);
                  setError(null);
                }}
                className="w-full text-center text-xs text-[#64748B] hover:text-[#1E293B] hover:underline"
              >
                Back to password sign-in
              </button>
            </form>
          )}

          <div className="mt-6 border-t border-[#E7E5E4] pt-4 text-center text-sm text-[#64748B]">
            New to TallyZero?{" "}
            <Link to="/register" className="font-medium text-[#1E293B] hover:underline">
              Create an account
            </Link>
          </div>
        </div>
      </div>
    </div>
  );
}
