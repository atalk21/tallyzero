import { useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router-dom";
import { ArrowRight } from "lucide-react";
import { useAuth } from "../context/AuthContext";
import { defaultDeviceLabel } from "../lib/api";

export function RegisterPage() {
  const { register } = useAuth();
  const navigate = useNavigate();

  const [email, setEmail] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [password, setPassword] = useState("");
  const [deviceLabel, setDeviceLabel] = useState(() => defaultDeviceLabel());
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    if (password.length < 8) {
      setError("Password must be at least 8 characters.");
      return;
    }
    setBusy(true);
    try {
      await register(
        email.trim(),
        password,
        displayName.trim() || undefined,
        deviceLabel.trim() || undefined
      );
      navigate("/", { replace: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not create account.");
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
            Create your TallyZero ledger
          </h1>
          <p className="mt-1.5 text-sm text-[#64748B]">
            Share one household budget across all your devices.
          </p>
        </div>

        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-7 shadow-sm">
          <form onSubmit={handleSubmit} className="space-y-4">
            {error && (
              <div className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3.5 py-2.5 text-sm text-[#B91C1C]">
                {error}
              </div>
            )}

            <div>
              <label className="block text-xs font-medium text-[#64748B]">Household / Name</label>
              <input
                type="text"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="The Smith Household"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm focus:border-[#1E293B] focus:outline-none"
              />
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">Email</label>
              <input
                type="email"
                required
                autoComplete="email"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                placeholder="you@example.com"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm focus:border-[#1E293B] focus:outline-none"
              />
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">
                Password (8+ characters)
              </label>
              <input
                type="password"
                required
                minLength={8}
                autoComplete="new-password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                placeholder="••••••••"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm focus:border-[#1E293B] focus:outline-none"
              />
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">Device Name</label>
              <input
                type="text"
                value={deviceLabel}
                onChange={(e) => setDeviceLabel(e.target.value)}
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm focus:border-[#1E293B] focus:outline-none"
              />
            </div>

            <button
              type="submit"
              disabled={busy}
              className="flex w-full items-center justify-center gap-2 rounded-lg bg-[#1E293B] px-4 py-2.5 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
            >
              {busy ? "Creating account…" : "Create Account"}
              <ArrowRight className="h-4 w-4" />
            </button>
          </form>

          <div className="mt-6 border-t border-[#E7E5E4] pt-4 text-center text-sm text-[#64748B]">
            Already have an account?{" "}
            <Link to="/login" className="font-medium text-[#1E293B] hover:underline">
              Sign in
            </Link>
          </div>
        </div>
      </div>
    </div>
  );
}
