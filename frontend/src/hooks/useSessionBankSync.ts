import { useEffect } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { api } from "../lib/api";
import { useToast } from "../context/ToastContext";

// Guards against React StrictMode double effects and re-renders within one page load.
const syncedSessions = new Set<string>();

/**
 * Once per authenticated app load, asks the server to sync SimpleFIN if auto-sync is on
 * and the last sync is older than the session cooldown. Failures are silent.
 */
export function useSessionBankSync(isAuthenticated: boolean, userId: string | undefined) {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  useEffect(() => {
    if (!isAuthenticated || !userId || syncedSessions.has(userId)) return;
    syncedSessions.add(userId);
    let cancelled = false;
    (async () => {
      try {
        const res = await api.simplefinSync(true);
        if (cancelled || !res.synced) return;
        await queryClient.invalidateQueries({ queryKey: ["simplefin"] });
        const changed = res.imported_count + (res.updated_pending_count ?? 0) + (res.removed_pending_count ?? 0);
        if (changed > 0) {
          await Promise.all([
            queryClient.invalidateQueries({ queryKey: ["transactions"] }),
            queryClient.invalidateQueries({ queryKey: ["budget"] }),
            queryClient.invalidateQueries({ queryKey: ["budgets"] }),
            queryClient.invalidateQueries({ queryKey: ["reports"] }),
          ]);
          pushToast(
            "info",
            res.imported_count > 0
              ? `Synced ${res.imported_count} new bank transaction(s) from SimpleFIN`
              : "Updated pending bank transactions from SimpleFIN"
          );
        }
      } catch {
        // Silent: bank sync should never block the app from loading.
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [isAuthenticated, userId, queryClient, pushToast]);
}
