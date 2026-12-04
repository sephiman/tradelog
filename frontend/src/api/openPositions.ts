import { useQuery } from "@tanstack/react-query";
import { apiClient } from "./client";
import type { PositionSide } from "./positions";

/** A futures position open at `fetchedAt`, as its venue reported it. Fields are null when the venue doesn't report them. */
export interface OpenPosition {
  sourceId: string;
  sourceLabel: string;
  exchange: string;
  symbol: string;
  side: PositionSide;
  openedAt: string | null;
  currency: string;
  qty: string;
  entryPrice: string | null;
  markPrice: string | null;
  unrealizedPnl: string | null;
  leverage: string | null;
  margin: string | null;
  liquidationPrice: string | null;
}

export interface OpenPositions {
  fetchedAt: string;
  sources: number;
  positions: OpenPosition[];
  failedSources: string[];
}

/** Read once, then only on Refresh: each read calls every exchange, so nothing refetches on its own. */
export function useOpenPositions(profileId: string | null, enabled: boolean) {
  return useQuery({
    enabled: !!profileId && enabled,
    queryKey: ["openPositions", profileId],
    queryFn: async () => (await apiClient.get<OpenPositions>(`/profiles/${profileId}/open-positions`)).data,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    refetchOnMount: false,
  });
}
