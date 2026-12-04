import { useQuery } from "@tanstack/react-query";
import { apiClient } from "./client";

export type BotType = "FUTURES_GRID" | "CROSS_FUTURES_GRID" | "SPOT_GRID";
export type BotDirection = "LONG" | "SHORT" | "NEUTRAL" | "BOTH";

/** A bot still running, as its venue reported it at `fetchedAt`. Money is null when the venue doesn't report it. */
export interface RunningBot {
  botId: string;
  sourceId: string;
  sourceLabel: string;
  exchange: string;
  type: BotType;
  symbol: string;
  direction: BotDirection;
  startedAt: string;
  name: string | null;
  currency: string;
  investment: string | null;
  profit: string | null;
  gridProfit: string | null;
  volume: string | null;
  fees: string | null;
  leverage: string | null;
}

export interface RunningBots {
  fetchedAt: string;
  sources: number;
  bots: RunningBot[];
  failedSources: string[];
}

/**
 * Read once, then only when the user presses refresh: each read calls the exchange, so the query
 * never goes stale on its own and is not refetched on focus, remount or reconnect.
 */
export function useRunningBots(profileId: string | null, enabled: boolean) {
  return useQuery({
    enabled: !!profileId && enabled,
    queryKey: ["bots", profileId, "running"],
    queryFn: async () => (await apiClient.get<RunningBots>(`/profiles/${profileId}/bots/running`)).data,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    refetchOnMount: false,
  });
}
