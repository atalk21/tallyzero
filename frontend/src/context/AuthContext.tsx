import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useState,
  type ReactNode,
} from "react";
import { useQueryClient } from "@tanstack/react-query";
import {
  api,
  loadStoredAuth,
  onAuthChange,
  saveStoredAuth,
  type StoredAuth,
} from "../lib/api";
import type { LoginResponse, TokenResponse, UserOut } from "../lib/types";

interface AuthContextValue {
  user: UserOut | null;
  sessionId: string | null;
  isAuthenticated: boolean;
  isLoading: boolean;
  login: (email: string, password: string, deviceLabel?: string) => Promise<LoginResponse>;
  verifyMfa: (mfaToken: string, code: string, deviceLabel?: string) => Promise<TokenResponse>;
  register: (
    email: string,
    password: string,
    displayName?: string,
    deviceLabel?: string
  ) => Promise<TokenResponse>;
  logout: () => Promise<void>;
  logoutAll: () => Promise<void>;
  refreshUser: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

function toStored(res: TokenResponse): StoredAuth {
  return {
    accessToken: res.access_token,
    refreshToken: res.refresh_token,
    sessionId: res.session_id,
    user: res.user,
  };
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const [auth, setAuth] = useState<StoredAuth | null>(() => loadStoredAuth());
  const [isLoading, setIsLoading] = useState<boolean>(() => loadStoredAuth() !== null);

  useEffect(() => {
    return onAuthChange((next) => {
      setAuth(next);
      if (!next) queryClient.clear();
    });
  }, [queryClient]);

  const refreshUser = useCallback(async () => {
    const current = loadStoredAuth();
    if (!current) {
      setAuth(null);
      setIsLoading(false);
      return;
    }
    try {
      const u = await api.me();
      const updated = { ...loadStoredAuth()!, user: u };
      saveStoredAuth(updated);
      setAuth(updated);
    } catch {
      saveStoredAuth(null);
      setAuth(null);
      queryClient.clear();
    } finally {
      setIsLoading(false);
    }
  }, [queryClient]);

  useEffect(() => {
    if (auth) {
      void refreshUser();
    } else {
      setIsLoading(false);
    }
    // Only validate on initial mount
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const applyTokens = useCallback((res: TokenResponse) => {
    const next = toStored(res);
    saveStoredAuth(next);
    setAuth(next);
    return res;
  }, []);

  const login = useCallback(
    async (email: string, password: string, deviceLabel?: string) => {
      const res = await api.login({ email, password, device_label: deviceLabel });
      if ("access_token" in res) {
        applyTokens(res);
      }
      return res;
    },
    [applyTokens]
  );

  const verifyMfa = useCallback(
    async (mfaToken: string, code: string, deviceLabel?: string) => {
      const res = await api.verifyMfa({ mfa_token: mfaToken, code, device_label: deviceLabel });
      return applyTokens(res);
    },
    [applyTokens]
  );

  const register = useCallback(
    async (email: string, password: string, displayName?: string, deviceLabel?: string) => {
      const res = await api.register({
        email,
        password,
        display_name: displayName || undefined,
        device_label: deviceLabel || undefined,
      });
      return applyTokens(res);
    },
    [applyTokens]
  );

  const logout = useCallback(async () => {
    const current = loadStoredAuth();
    try {
      if (current) await api.logout(current.refreshToken);
    } catch {
      // Clear local session even if server already revoked it
    } finally {
      saveStoredAuth(null);
      setAuth(null);
      queryClient.clear();
    }
  }, [queryClient]);

  const logoutAll = useCallback(async () => {
    try {
      await api.logoutAll();
    } finally {
      saveStoredAuth(null);
      setAuth(null);
      queryClient.clear();
    }
  }, [queryClient]);

  return (
    <AuthContext.Provider
      value={{
        user: auth?.user ?? null,
        sessionId: auth?.sessionId ?? null,
        isAuthenticated: Boolean(auth?.accessToken),
        isLoading,
        login,
        verifyMfa,
        register,
        logout,
        logoutAll,
        refreshUser,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth must be used within AuthProvider");
  return ctx;
}
