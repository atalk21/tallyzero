import { useState } from "react";
import { NavLink, Outlet, useLocation, useNavigate } from "react-router-dom";
import {
  BarChart3,
  CalendarClock,
  CheckCircle2,
  FileSpreadsheet,
  LayoutGrid,
  LogOut,
  Menu,
  ReceiptText,
  RefreshCw,
  ShieldCheck,
  X,
} from "lucide-react";
import { useAuth } from "../context/AuthContext";
import { ThemeToggle } from "./ThemeToggle";
import { useSyncPoller } from "../hooks/useSyncPoller";
import { useSessionBankSync } from "../hooks/useSessionBankSync";

const NAV_ITEMS = [
  { to: "/", label: "Budget", icon: LayoutGrid, end: true },
  { to: "/transactions", label: "Transactions", icon: ReceiptText, end: false },
  { to: "/import", label: "Import", icon: FileSpreadsheet, end: false },
  { to: "/recurring", label: "Recurring", icon: CalendarClock, end: false },
  { to: "/reports", label: "Reports", icon: BarChart3, end: false },
  { to: "/settings", label: "Security", icon: ShieldCheck, end: false },
];

export function AppShell() {
  const location = useLocation();
  const { user, isAuthenticated, logout } = useAuth();
  const navigate = useNavigate();
  const sync = useSyncPoller(isAuthenticated);
  useSessionBankSync(isAuthenticated, user?.id);
  const [mobileOpen, setMobileOpen] = useState(false);

  const handleLogout = async () => {
    await logout();
    navigate("/login", { replace: true });
  };

  return (
    <div className="min-h-screen bg-[#FAF9F6] text-[#1E293B]">
      <header className="sticky top-0 z-30 border-b border-[#E7E5E4] bg-white/95 backdrop-blur">
        <div className="mx-auto flex h-16 max-w-7xl items-center justify-between gap-4 px-4 sm:px-6 lg:px-8">
          <div className="flex items-center gap-6">
            <NavLink to="/" className="flex items-center gap-2.5">
              <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-[#1E293B] font-serif text-base font-bold text-[#FAF9F6]">
                0
              </span>
              <span className="font-serif text-xl font-semibold tracking-tight text-[#1E293B]">
                TallyZero
              </span>
            </NavLink>

            <nav className="hidden items-center gap-1 md:flex">
              {NAV_ITEMS.map(({ to, label, icon: Icon, end }) => (
                <NavLink
                  key={to}
                  to={to}
                  end={end}
                  className={({ isActive }) => {
                    const active = isActive || (to === "/" && location.pathname.startsWith("/budget"));
                    return `flex items-center gap-1.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors ${
                      active
                        ? "bg-[#1E293B] text-white"
                        : "text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
                    }`
                  }
                  }
                >
                  <Icon className="h-4 w-4" />
                  {label}
                </NavLink>
              ))}
            </nav>
          </div>

          <div className="flex items-center gap-3">
            <div
              className="hidden items-center gap-1.5 rounded-full border border-[#E7E5E4] bg-[#FAF9F6] px-2.5 py-1 text-xs text-[#64748B] sm:flex"
              title={
                sync.lastSyncedAt
                  ? `Last synced at ${sync.lastSyncedAt.toLocaleTimeString()}`
                  : "Live household sync"
              }
            >
              {sync.status === "updating" ? (
                <>
                  <RefreshCw className="h-3.5 w-3.5 animate-spin text-[#0F766E]" />
                  <span>Syncing…</span>
                </>
              ) : (
                <>
                  <CheckCircle2 className="h-3.5 w-3.5 text-[#0F766E]" />
                  <span>Synced</span>
                </>
              )}
            </div>

            <span className="hidden max-w-[180px] truncate text-xs text-[#64748B] lg:inline">
              {user?.display_name || user?.email}
            </span>

            <ThemeToggle className="hidden sm:inline-flex" />

            <button
              type="button"
              onClick={handleLogout}
              className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-xs font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
            >
              <LogOut className="h-3.5 w-3.5" />
              <span className="hidden sm:inline">Sign Out</span>
            </button>

            <button
              type="button"
              onClick={() => setMobileOpen((v) => !v)}
              className="rounded-lg p-2 text-[#64748B] hover:bg-[#FAF9F6] md:hidden"
              aria-label="Toggle navigation"
            >
              {mobileOpen ? <X className="h-5 w-5" /> : <Menu className="h-5 w-5" />}
            </button>
          </div>
        </div>

        {mobileOpen && (
          <nav className="border-t border-[#E7E5E4] bg-white px-4 py-3 md:hidden">
            <div className="grid grid-cols-2 gap-1.5">
              {NAV_ITEMS.map(({ to, label, icon: Icon, end }) => (
                <NavLink
                  key={to}
                  to={to}
                  end={end}
                  onClick={() => setMobileOpen(false)}
                  className={({ isActive }) => {
                    const active = isActive || (to === "/" && location.pathname.startsWith("/budget"));
                    return `flex items-center gap-2 rounded-lg px-3 py-2 text-sm font-medium ${
                      active ? "bg-[#1E293B] text-white" : "text-[#64748B] hover:bg-[#FAF9F6]"
                    }`
                  }
                  }
                >
                  <Icon className="h-4 w-4" />
                  {label}
                </NavLink>
              ))}
            </div>
            <div className="mt-3 flex items-center justify-between border-t border-[#E7E5E4] pt-3 sm:hidden">
              <span className="text-xs font-medium text-[#64748B]">Appearance</span>
              <ThemeToggle />
            </div>
          </nav>
        )}
      </header>

      <main className="mx-auto max-w-7xl px-4 py-6 sm:px-6 lg:px-8">
        <Outlet />
      </main>
    </div>
  );
}
