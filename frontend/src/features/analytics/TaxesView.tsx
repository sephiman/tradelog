import { useTranslation } from "react-i18next";
import { useTaxSummary, type TaxYear } from "@/api/taxes";
import { Badge, Card, CardBody } from "@/components/ui/primitives";
import { QueryError } from "@/components/ui/QueryError";
import { fmtUsd, pnlTone } from "@/lib/format";
import { cn } from "@/lib/cn";
import { DASH } from "./display";
import { MetricCard } from "./MetricCard";

const eur = (value: string | null, sign = false) => (value === null ? DASH : `${fmtUsd(value, { sign })} €`);
const pct = (value: string) => `${Number(value).toLocaleString(undefined, { maximumFractionDigits: 2 })}%`;
const head = "px-3 py-2 text-right font-medium";
const cell = "px-3 py-2 text-right tabular-nums";

/** Yearly tax estimates side by side per country; independent of the dashboard filters. */
export function TaxesView({ profileId }: { profileId: string | null }) {
  const { t } = useTranslation();
  const { data, isLoading, isError, refetch } = useTaxSummary(profileId);

  if (isError) {
    return (
      <Card>
        <CardBody>
          <QueryError onRetry={() => void refetch()} />
        </CardBody>
      </Card>
    );
  }
  if (isLoading || !data) {
    return (
      <Card>
        <CardBody>
          <p className="text-sm text-gray-500">{t("common.loading")}</p>
        </CardBody>
      </Card>
    );
  }

  return (
    <div className="space-y-6">
      <p className="rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-800 dark:border-amber-700 dark:bg-amber-950/40 dark:text-amber-200">
        {t("taxes.disclaimer")}
      </p>
      {data.years.length === 0 ? (
        <Card>
          <CardBody>
            <p className="py-12 text-center text-sm text-gray-500 dark:text-gray-400">{t("analytics.noData")}</p>
          </CardBody>
        </Card>
      ) : (
        <>
          <SpainCard years={data.years} />
          <NetherlandsCard years={data.years.filter((y) => y.netherlands !== null)} />
        </>
      )}
    </div>
  );
}

function YearCell({ y }: { y: TaxYear }) {
  const { t } = useTranslation();
  return (
    <td className="px-3 py-2 font-medium">
      {y.year}
      {y.provisional && (
        <span className="ml-2">
          <Badge>{t("taxes.provisional")}</Badge>
        </span>
      )}
    </td>
  );
}

function SpainCard({ years }: { years: TaxYear[] }) {
  const { t } = useTranslation();
  return (
    <MetricCard title={t("taxes.spain.title")} info={t("taxes.spain.info")} allowExpand={false}>
      <div className="space-y-3">
        <p className="text-sm text-gray-600 dark:text-gray-300">{t("taxes.spain.summary")}</p>
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead className="text-xs text-gray-500 dark:text-gray-400">
              <tr className="border-b border-gray-200 dark:border-gray-700">
                <th className="px-3 py-2 text-left font-medium">{t("taxes.col.year")}</th>
                <th className={head}>{t("taxes.col.trades")}</th>
                <th className={head}>{t("taxes.col.gains")}</th>
                <th className={head}>{t("taxes.col.losses")}</th>
                <th className={head}>{t("taxes.col.net")}</th>
                <th className={head}>{t("taxes.col.lossesApplied")}</th>
                <th className={head}>{t("taxes.col.taxableBase")}</th>
                <th className={head}>{t("taxes.col.tax")}</th>
                <th className={head}>{t("taxes.col.carryForward")}</th>
              </tr>
            </thead>
            <tbody>
              {years.map((y) => (
                <tr key={y.year} className="border-b border-gray-100 dark:border-gray-800">
                  <YearCell y={y} />
                  <td className={cell}>{y.trades}</td>
                  <td className={cell}>{eur(y.spain.gainsEur)}</td>
                  <td className={cell}>{eur(y.spain.lossesEur)}</td>
                  <td className={cn(cell, pnlTone(y.spain.netEur))} title={`${fmtUsd(y.netPnlUsd, { sign: true })} USDT`}>
                    {eur(y.spain.netEur, true)}
                  </td>
                  <td className={cell}>{eur(y.spain.lossesAppliedEur)}</td>
                  <td className={cell}>{eur(y.spain.taxableBaseEur)}</td>
                  <td className={cn(cell, "font-semibold")}>{eur(y.spain.taxEur)}</td>
                  <td className={cell}>{eur(y.spain.carryForwardEur)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </MetricCard>
  );
}

function NetherlandsCard({ years }: { years: TaxYear[] }) {
  const { t } = useTranslation();
  return (
    <MetricCard title={t("taxes.nl.title")} info={t("taxes.nl.info")} allowExpand={false}>
      <div className="space-y-3">
        <p className="rounded-md bg-violet-50 px-3 py-2 text-sm font-medium text-violet-800 dark:bg-violet-950/40 dark:text-violet-200">
          {t("taxes.nl.summary")}
        </p>
        {years.length === 0 ? (
          <p className="py-6 text-center text-sm text-gray-500 dark:text-gray-400">{t("taxes.nl.none")}</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead className="text-xs text-gray-500 dark:text-gray-400">
                <tr className="border-b border-gray-200 dark:border-gray-700">
                  <th className="px-3 py-2 text-left font-medium">{t("taxes.col.year")}</th>
                  <th className={head}>{t("taxes.col.wealth")}</th>
                  <th className={head}>{t("taxes.col.allowance")}</th>
                  <th className={head}>{t("taxes.col.deemedPct")}</th>
                  <th className={head}>{t("taxes.col.deemedReturn")}</th>
                  <th className={head}>{t("taxes.col.rate")}</th>
                  <th className={head}>{t("taxes.col.tax")}</th>
                  <th className={head}>{t("taxes.col.actualReturn")}</th>
                </tr>
              </thead>
              <tbody>
                {years.map((y) => {
                  const nl = y.netherlands!;
                  return (
                    <tr key={y.year} className="border-b border-gray-100 dark:border-gray-800">
                      <YearCell y={y} />
                      <td
                        className={cell}
                        title={nl.wealthUsd === null ? t("taxes.nl.noCapital") : `${fmtUsd(nl.wealthUsd)} USDT`}
                      >
                        {eur(nl.wealthEur)}
                      </td>
                      <td className={cell}>{eur(nl.allowanceEur)}</td>
                      <td className={cell}>{pct(nl.deemedReturnPct)}</td>
                      <td className={cell}>{eur(nl.deemedReturnEur)}</td>
                      <td className={cell}>{pct(nl.taxRatePct)}</td>
                      <td className={cn(cell, "font-semibold")}>{eur(nl.taxEur)}</td>
                      <td className={cn(cell, "text-gray-500 dark:text-gray-400")}>{eur(y.netPnlEur, true)}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
        <p className="text-xs text-gray-500 dark:text-gray-400">{t("taxes.nl.footnote")}</p>
      </div>
    </MetricCard>
  );
}
