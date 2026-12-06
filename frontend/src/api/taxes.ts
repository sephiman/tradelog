import { useQuery } from "@tanstack/react-query";
import { apiClient } from "./client";

/** Money fields are EUR decimal strings unless named Usd. */
export interface SpainTax {
  gainsEur: string;
  lossesEur: string;
  netEur: string;
  lossesAppliedEur: string;
  taxableBaseEur: string;
  taxEur: string | null;
  carryForwardEur: string;
}

export interface NetherlandsTax {
  peildatum: string;
  wealthUsd: string | null;
  wealthEur: string | null;
  allowanceEur: string;
  deemedReturnPct: string;
  taxRatePct: string;
  deemedReturnEur: string | null;
  taxEur: string | null;
}

export interface TaxYear {
  year: number;
  provisional: boolean;
  netPnlUsd: string;
  netPnlEur: string;
  trades: number;
  spain: SpainTax;
  netherlands: NetherlandsTax | null;
}

export interface TaxSummary {
  years: TaxYear[];
  timeZone: string;
}

export function useTaxSummary(profileId: string | null) {
  return useQuery({
    enabled: !!profileId,
    queryKey: ["taxes", profileId],
    queryFn: async () => (await apiClient.get<TaxSummary>(`/profiles/${profileId}/taxes`)).data,
  });
}
