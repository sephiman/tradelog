import { useMemo } from "react";
import { useTranslation } from "react-i18next";
import Decimal from "decimal.js";
import { useDataSources } from "@/api/dataSources";
import { useOpenPositions, type OpenPosition } from "@/api/openPositions";
import { hasOpenPositions } from "@/lib/sourceKinds";
import { Badge, Button } from "@/components/ui/primitives";
import { QueryError } from "@/components/ui/QueryError";
import { fmtDateTime, fmtNum, fmtPrice, fmtUsd, pnlTone, toDecimal } from "@/lib/format";
import { cn } from "@/lib/cn";
import { DASH, fmtDuration, fmtPctFraction } from "./display";
import { MetricCard } from "./MetricCard";

const DOLLARS = new Set(["USDT", "USDC", "USD"]);

/** Unrealized PnL over the margin backing it, or null when either is missing or the margin is zero. */
function returnOnMargin(p: OpenPosition): number | null {
  if (p.unrealizedPnl === null || p.margin === null) return null;
  const margin = toDecimal(p.margin);
  return margin.isZero() ? null : toDecimal(p.unrealizedPnl).div(margin).toNumber();
}

/** Sums one money field over the dollar-settled positions that report it; null when none do. */
function totalOf(positions: OpenPosition[], pick: (p: OpenPosition) => string | null): string | null {
  const values = positions.filter((p) => DOLLARS.has(p.currency)).map(pick).filter((v): v is string => v !== null);
  return values.length === 0 ? null : values.reduce((sum, v) => sum.plus(toDecimal(v)), new Decimal(0)).toString();
}

const money = (value: string | null, sign = false) => (value === null ? DASH : fmtUsd(value, { sign }));
const price = (value: string | null) => (value === null ? DASH : fmtPrice(value));

/**
 * Futures positions open right now on the profile's exchanges, read when the tab first opens and
 * afterwards only on Refresh — never polled. Hidden for profiles with no venue that reports them.
 */
export function OpenPositionsCard({ profileId, exchange }: { profileId: string | null; exchange: string }) {
  const { t } = useTranslation();
  const { data: sources = [] } = useDataSources(profileId);
  const venues = sources.filter((s) => hasOpenPositions(s.kind) && s.status !== "DISABLED");
  const { data, isLoading, isFetching, isError, refetch } = useOpenPositions(profileId, venues.length > 0);

  const positions = useMemo(
    () => (data?.positions ?? []).filter((p) => exchange === "ALL" || p.exchange === exchange),
    [data, exchange],
  );

  if (venues.length === 0) return null;

  const refresh = (
    <Button variant="secondary" onClick={() => void refetch()} disabled={isFetching}>
      {isFetching ? t("openPositions.refreshing") : t("openPositions.refresh")}
    </Button>
  );

  return (
    <MetricCard title={t("openPositions.title")} info={t("openPositions.info")} action={refresh}>
      {isError ? (
        <QueryError onRetry={() => void refetch()} />
      ) : isLoading || !data ? (
        <p className="text-sm text-gray-500 dark:text-gray-400">{t("openPositions.loading")}</p>
      ) : (
        <div className="space-y-3">
          {data.failedSources.length > 0 && (
            <p className="text-sm text-amber-600 dark:text-amber-400">
              {t("openPositions.failed", { sources: data.failedSources.join(", ") })}
            </p>
          )}
          {positions.length === 0 ? (
            <p className="py-6 text-center text-sm text-gray-500 dark:text-gray-400">{t("openPositions.none")}</p>
          ) : (
            <PositionsTable positions={positions} fetchedAt={data.fetchedAt} />
          )}
          <p className="text-xs text-gray-500 dark:text-gray-400">
            {t("openPositions.fetchedAt", { at: fmtDateTime(data.fetchedAt) })}
          </p>
        </div>
      )}
    </MetricCard>
  );
}

function PositionsTable({ positions, fetchedAt }: { positions: OpenPosition[]; fetchedAt: string }) {
  const { t } = useTranslation();
  const now = new Date(fetchedAt).getTime();
  const totalPnl = totalOf(positions, (p) => p.unrealizedPnl);
  const totalMargin = totalOf(positions, (p) => p.margin);
  const head = "px-3 py-2 text-right font-medium";
  const cell = "px-3 py-2 text-right tabular-nums";

  return (
    <div className="overflow-x-auto">
      <table className="w-full text-sm">
        <thead className="text-xs text-gray-500 dark:text-gray-400">
          <tr className="border-b border-gray-200 dark:border-gray-700">
            <th className="px-3 py-2 text-left font-medium">{t("openPositions.col.position")}</th>
            <th className={head}>{t("openPositions.col.open")}</th>
            <th className={head}>{t("openPositions.col.size")}</th>
            <th className={head}>{t("openPositions.col.entry")}</th>
            <th className={head}>{t("openPositions.col.mark")}</th>
            <th className={head}>{t("openPositions.col.margin")}</th>
            <th className={head}>{t("openPositions.col.pnl")}</th>
            <th className={head}>{t("openPositions.col.roe")}</th>
            <th className={head}>{t("openPositions.col.liquidation")}</th>
          </tr>
        </thead>
        <tbody>
          {positions.map((p, i) => {
            const roe = returnOnMargin(p);
            return (
              <tr key={`${p.sourceId}-${p.symbol}-${p.side}-${i}`} className="border-b border-gray-100 dark:border-gray-800">
                <td className="px-3 py-2">
                  <div className="font-medium">
                    {p.symbol}
                    <span className="ml-2 text-xs text-gray-500 dark:text-gray-400">{p.sourceLabel}</span>
                  </div>
                  <div className="mt-1 flex flex-wrap items-center gap-1">
                    <Badge tone={p.side === "LONG" ? "green" : "red"}>{t(`openPositions.side.${p.side}`)}</Badge>
                    {p.leverage && <Badge>{`${fmtNum(p.leverage, 2)}x`}</Badge>}
                  </div>
                </td>
                <td className={cell} title={p.openedAt ? fmtDateTime(p.openedAt) : undefined}>
                  {p.openedAt ? fmtDuration(Math.max(0, now - new Date(p.openedAt).getTime())) : DASH}
                </td>
                <td className={cell}>{fmtNum(p.qty)}</td>
                <td className={cell}>{price(p.entryPrice)}</td>
                <td className={cell}>{price(p.markPrice)}</td>
                <td className={cell}>{money(p.margin)}</td>
                <td className={cn(cell, "font-medium", p.unrealizedPnl !== null && pnlTone(p.unrealizedPnl))}>
                  {money(p.unrealizedPnl, true)}
                </td>
                <td className={cn(cell, roe !== null && pnlTone(roe))}>{fmtPctFraction(roe, 2)}</td>
                <td className={cell}>{price(p.liquidationPrice)}</td>
              </tr>
            );
          })}
        </tbody>
        {positions.length > 1 && (
          <tfoot>
            <tr className="font-medium">
              <td className="px-3 py-2">{t("openPositions.total")}</td>
              <td colSpan={4} />
              <td className={cell}>{money(totalMargin)}</td>
              <td className={cn(cell, totalPnl !== null && pnlTone(totalPnl))}>{money(totalPnl, true)}</td>
              <td colSpan={2} />
            </tr>
          </tfoot>
        )}
      </table>
    </div>
  );
}
