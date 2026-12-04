import { useMemo } from "react";
import { useTranslation } from "react-i18next";
import Decimal from "decimal.js";
import { useDataSources } from "@/api/dataSources";
import { useRunningBots, type RunningBot } from "@/api/bots";
import { hasRunningBots } from "@/lib/sourceKinds";
import { Badge, Button } from "@/components/ui/primitives";
import { QueryError } from "@/components/ui/QueryError";
import { fmtDateTime, fmtNum, fmtUsd, pnlTone, toDecimal } from "@/lib/format";
import { cn } from "@/lib/cn";
import { DASH, fmtDuration, fmtPctFraction } from "./display";
import { MetricCard } from "./MetricCard";

const STABLES = new Set(["USDT", "USDC"]);

/** Profit over investment, or null when either is missing or the investment is zero. */
function roiOf(bot: RunningBot): number | null {
  if (bot.profit === null || bot.investment === null) return null;
  const invested = toDecimal(bot.investment);
  return invested.isZero() ? null : toDecimal(bot.profit).div(invested).toNumber();
}

/** Sums one money field over the stablecoin-quoted bots that report it; null when none do. */
function totalOf(bots: RunningBot[], pick: (b: RunningBot) => string | null): string | null {
  const values = bots.filter((b) => STABLES.has(b.currency)).map(pick).filter((v): v is string => v !== null);
  return values.length === 0 ? null : values.reduce((sum, v) => sum.plus(toDecimal(v)), new Decimal(0)).toString();
}

const money = (value: string | null, sign = false) => (value === null ? DASH : fmtUsd(value, { sign }));

/**
 * The bots still running on the profile's bot venues, read from the exchange when the Open operations tab
 * first opens and afterwards only on Refresh — never polled. Hidden for profiles with no bot venue.
 */
export function RunningBotsCard({ profileId, exchange }: { profileId: string | null; exchange: string }) {
  const { t } = useTranslation();
  const { data: sources = [] } = useDataSources(profileId);
  const botSources = sources.filter((s) => hasRunningBots(s.kind) && s.status !== "DISABLED");
  const { data, isLoading, isFetching, isError, refetch } = useRunningBots(profileId, botSources.length > 0);

  const bots = useMemo(
    () => (data?.bots ?? []).filter((b) => exchange === "ALL" || b.exchange === exchange),
    [data, exchange],
  );

  if (botSources.length === 0) return null;

  const refresh = (
    <Button variant="secondary" onClick={() => void refetch()} disabled={isFetching}>
      {isFetching ? t("bots.refreshing") : t("bots.refresh")}
    </Button>
  );

  return (
    <MetricCard title={t("bots.title")} info={t("bots.info")} action={refresh}>
      {isError ? (
        <QueryError onRetry={() => void refetch()} />
      ) : isLoading || !data ? (
        <p className="text-sm text-gray-500 dark:text-gray-400">{t("bots.loading")}</p>
      ) : (
        <div className="space-y-3">
          <p className="text-xs text-gray-500 dark:text-gray-400">{t("bots.sinceStart")}</p>
          {data.failedSources.length > 0 && (
            <p className="text-sm text-amber-600 dark:text-amber-400">
              {t("bots.failed", { sources: data.failedSources.join(", ") })}
            </p>
          )}
          {bots.length === 0 ? (
            <p className="py-6 text-center text-sm text-gray-500 dark:text-gray-400">{t("bots.none")}</p>
          ) : (
            <BotsTable bots={bots} fetchedAt={data.fetchedAt} />
          )}
          <p className="text-xs text-gray-500 dark:text-gray-400">{t("bots.fetchedAt", { at: fmtDateTime(data.fetchedAt) })}</p>
        </div>
      )}
    </MetricCard>
  );
}

function BotsTable({ bots, fetchedAt }: { bots: RunningBot[]; fetchedAt: string }) {
  const { t } = useTranslation();
  const now = new Date(fetchedAt).getTime();
  const totalProfit = totalOf(bots, (b) => b.profit);
  const totalInvestment = totalOf(bots, (b) => b.investment);
  const head = "px-3 py-2 text-right font-medium";
  const cell = "px-3 py-2 text-right tabular-nums";

  return (
    <div className="overflow-x-auto">
      <table className="w-full text-sm">
        <thead className="text-xs text-gray-500 dark:text-gray-400">
          <tr className="border-b border-gray-200 dark:border-gray-700">
            <th className="px-3 py-2 text-left font-medium">{t("bots.col.bot")}</th>
            <th className={head}>{t("bots.col.running")}</th>
            <th className={head}>{t("bots.col.investment")}</th>
            <th className={head}>{t("bots.col.profit")}</th>
            <th className={head}>{t("bots.col.roi")}</th>
            <th className={head}>{t("bots.col.gridProfit")}</th>
            <th className={head}>{t("bots.col.volume")}</th>
          </tr>
        </thead>
        <tbody>
          {bots.map((bot) => {
            const roi = roiOf(bot);
            return (
              <tr key={`${bot.sourceId}-${bot.botId}`} className="border-b border-gray-100 dark:border-gray-800">
                <td className="px-3 py-2">
                  <div className="font-medium">
                    {bot.symbol}
                    {bot.name && <span className="ml-2 text-xs text-gray-500 dark:text-gray-400">{bot.name}</span>}
                  </div>
                  <div className="mt-1 flex flex-wrap items-center gap-1">
                    <Badge tone="sky">{t(`bots.type.${bot.type}`)}</Badge>
                    <Badge>{t(`bots.direction.${bot.direction}`)}</Badge>
                    {bot.leverage && <Badge>{`${fmtNum(bot.leverage, 2)}x`}</Badge>}
                  </div>
                </td>
                <td className={cell} title={fmtDateTime(bot.startedAt)}>
                  {fmtDuration(Math.max(0, now - new Date(bot.startedAt).getTime()))}
                </td>
                <td className={cell}>{money(bot.investment)}</td>
                <td className={cn(cell, "font-medium", bot.profit !== null && pnlTone(bot.profit))}>
                  {bot.profit === null ? <span title={t("bots.notReported")}>{DASH}</span> : money(bot.profit, true)}
                </td>
                <td className={cn(cell, roi !== null && pnlTone(roi))}>{fmtPctFraction(roi, 2)}</td>
                <td className={cell}>{money(bot.gridProfit, true)}</td>
                <td className={cell}>{money(bot.volume)}</td>
              </tr>
            );
          })}
        </tbody>
        {bots.length > 1 && (
          <tfoot>
            <tr className="font-medium">
              <td className="px-3 py-2">{t("bots.total")}</td>
              <td />
              <td className={cell}>{money(totalInvestment)}</td>
              <td className={cn(cell, totalProfit !== null && pnlTone(totalProfit))}>{money(totalProfit, true)}</td>
              <td colSpan={3} />
            </tr>
          </tfoot>
        )}
      </table>
    </div>
  );
}
