import { useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { api } from "../lib/api";

export interface SyncState {
  status: "idle" | "synced" | "updating";
  lastSyncedAt: Date | null;
}

/**
 * Polls /api/v1/sync/changes?since_seq=... every 8 seconds while signed in and tab visible.
 * When changes arrive from another device (e.g., spouse's phone), invalidates relevant React Query caches.
 */
export function useSyncPoller(enabled: boolean): SyncState {
  const queryClient = useQueryClient();
  const seqRef = useRef<number | null>(null);
  const [state, setState] = useState<SyncState>({ status: "idle", lastSyncedAt: null });

  useEffect(() => {
    if (!enabled) {
      seqRef.current = null;
      setState({ status: "idle", lastSyncedAt: null });
      return;
    }

    let cancelled = false;

    const poll = async () => {
      if (cancelled || document.visibilityState !== "visible") return;
      try {
        const currentSeq = seqRef.current ?? 0;
        const res = await api.syncChanges(currentSeq, 200);
        if (cancelled) return;

        // First poll establishes the baseline watermark without triggering redundant refetches.
        if (seqRef.current === null) {
          seqRef.current = res.next_seq;
          setState({ status: "synced", lastSyncedAt: new Date() });
          return;
        }

        if (res.changes.length > 0) {
          seqRef.current = res.next_seq;
          setState({ status: "updating", lastSyncedAt: new Date() });
          await Promise.all([
            queryClient.invalidateQueries({ queryKey: ["budgets"] }),
            queryClient.invalidateQueries({ queryKey: ["budget"] }),
            queryClient.invalidateQueries({ queryKey: ["transactions"] }),
            queryClient.invalidateQueries({ queryKey: ["recurring"] }),
            queryClient.invalidateQueries({ queryKey: ["reports"] }),
          ]);
          if (!cancelled) {
            setState({ status: "synced", lastSyncedAt: new Date() });
          }
        } else {
          setState((prev) => ({
            status: "synced",
            lastSyncedAt: prev.lastSyncedAt ?? new Date(),
          }));
        }
      } catch {
        // Silently retry on next interval (auth errors are handled by apiFetch)
      }
    };

    void poll();
    const interval = window.setInterval(() => void poll(), 8000);
    const onVis = () => {
      if (document.visibilityState === "visible") void poll();
    };
    document.addEventListener("visibilitychange", onVis);

    return () => {
      cancelled = true;
      window.clearInterval(interval);
      document.removeEventListener("visibilitychange", onVis);
    };
  }, [enabled, queryClient]);

  return state;
}
