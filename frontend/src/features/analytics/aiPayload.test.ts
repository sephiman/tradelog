import { describe, expect, it } from "vitest";
import type { CapitalOverview } from "@/api/capital";
import type { PositionTagView, PositionSide } from "@/api/positions";
import type { ClosedPosition } from "@/api/analytics";
import type { Tag, TagGroup } from "@/api/taxonomy";
import {
  anonymizeTags,
  buildAiStylePayload,
  clampScopeEndDate,
  MAX_INLINE_TRADES,
  MIN_BUCKET_SAMPLE,
  MIN_COARSE_BUCKET_SAMPLE,
  resolveTagLabels,
} from "./aiPayload";
import { citationPositionsQuery, formatCitationPath } from "./citationLabel";
import i18n from "@/i18n";

const TZ = "UTC";

function position(overrides: Partial<ClosedPosition> & { closedAt: string }): ClosedPosition {
  const { closedAt, ...rest } = overrides;
  return {
    id: rest.id ?? Math.random().toString(36).slice(2),
    source: "BINANCE",
    exchange: "Bybit",
    symbolBase: "BTC",
    symbolQuote: "USDT",
    side: "LONG" as PositionSide,
    openedAt: closedAt,
    closedAt,
    qty: "1",
    entryPrice: "100",
    exitPrice: "110",
    realizedPnl: "10",
    netPnl: "8",
    fees: "1",
    funding: "1",
    volume: "210",
    tags: [],
    ...rest,
  } as ClosedPosition;
}

function rowsWithHours(hours: number[]): ClosedPosition[] {
  // 2026-01-15 is a Thursday; the hour of `closedAt` drives the byHour buckets.
  return hours.map((h, i) =>
    position({ closedAt: `2026-01-15T${String(h).padStart(2, "0")}:00:00Z`, id: `p${i}` }),
  );
}

const origenTags: Tag[] = [
  { id: "tag-b-id", code: "copy", name: "Copy", sortOrder: 20, archivedAt: null },
  { id: "tag-a-id", code: "discrecional", name: "Discrecional", sortOrder: 10, archivedAt: null },
];

function tagged(id: string, tagId: string): ClosedPosition {
  const tag: PositionTagView = { groupId: "g1", groupCode: "origen", groupName: "Origen", tagId, tagName: "x" };
  return position({ closedAt: "2026-01-15T10:00:00Z", id, tags: [tag] });
}

const capital: CapitalOverview = {
  entries: [
    { exchange: "Bybit", amount: "1000.00", anchorDate: "2026-01-01", anchorAmount: "1000.00", dormant: false },
    { exchange: "Ghost", amount: null, anchorDate: null, anchorAmount: null, dormant: false },
    { exchange: "Dormant", amount: "0", anchorDate: "2026-01-01", anchorAmount: "0", dormant: true },
  ],
  total: "1000.00",
  riskPercents: { pct1: "1", pct2: "2" },
  snapshotFrequency: "DAILY",
  fetchExchangeBalances: false,
  balanceExchanges: [],
  knownExchanges: ["Bybit"],
  hasAnchors: true,
  timeZone: TZ,
};

function payload(rows: ClosedPosition[], extra: Partial<Parameters<typeof buildAiStylePayload>[0]> = {}) {
  return buildAiStylePayload({
    rows,
    scope: { periodPreset: "all", rangeFrom: null, rangeTo: null, exchange: "ALL", origen: null, timeZone: TZ },
    origenTags,
    capital,
    roi: { roi: "0.05", startCapital: "1000", netPnl: "50", cutDate: null },
    monthlyRoi: new Map([["2026-1", { month: 1, roi: "0.05", startCapital: "1000", netPnl: "50" }]]),
    ...extra,
  });
}

describe("buildAiStylePayload", () => {
  it("keeps buckets at or above the minimum sample and counts the dropped ones", () => {
    // 10 trades at 14:00 (kept) and 3 at 3:00 (dropped).
    const p = payload([...rowsWithHours(Array(10).fill(14)), ...rowsWithHours(Array(3).fill(3))]);
    expect(MIN_BUCKET_SAMPLE).toBe(10);
    expect(p.byHour.minSample).toBe(10);
    expect(p.byHour.buckets).toEqual([{ hour: 14, n: 10, winRatePct: 100, totalPnl: 80, expectancy: 8 }]);
    expect(p.byHour.droppedBuckets).toBe(1);
    // Empty buckets (no trades at all) are neither kept nor counted as dropped.
    expect(p.byHour.buckets.every((b) => b.n >= MIN_BUCKET_SAMPLE)).toBe(true);
  });

  it("anonymizes origen tags and keeps the real names out of the payload", () => {
    const rows = [
      tagged("a1", "tag-a-id"), tagged("a2", "tag-a-id"), tagged("a3", "tag-a-id"),
      tagged("a4", "tag-a-id"), tagged("a5", "tag-a-id"), tagged("a6", "tag-a-id"),
      tagged("a7", "tag-a-id"), tagged("a8", "tag-a-id"), tagged("a9", "tag-a-id"), tagged("a10", "tag-a-id"),
      tagged("b1", "tag-b-id"), tagged("b2", "tag-b-id"),
    ];
    const p = payload(rows);
    expect(p.tagMap).toEqual({ "Tag A": "tag-a-id", "Tag B": "tag-b-id" });
    expect(p.byOrigen?.buckets.map((b) => b.tag)).toEqual(["Tag A"]);
    expect(p.byOrigen?.droppedBuckets).toBe(1);
    const serialized = JSON.stringify(p);
    expect(serialized).not.toContain("Discrecional");
    expect(serialized).not.toContain("Copy");
  });

  it("summarizes with sample sizes from computeStats and period ROI", () => {
    const wins = rowsWithHours(Array(7).fill(10)).map((r, i) => ({ ...r, netPnl: i < 5 ? "10" : "-4" }));
    const p = payload(wins);
    expect(p.summary.n).toBe(7);
    expect(p.summary.wins).toBe(5);
    expect(p.summary.losses).toBe(2);
    expect(p.summary.winRatePct).toBe(71.4);
    expect(p.roi?.roiPct).toBe(5);
    expect(p.capitalAndRisk?.total).toEqual({ capital: 1000, maxLossAtPct1: 10, maxLossAtPct2: 20 });
    // Dormant and un-anchored venues are out, exactly like the Capital & risk card.
    expect(p.capitalAndRisk?.byExchange.map((e) => e.exchange)).toEqual(["Bybit"]);
  });

  it("records the filter scope it was built from", () => {
    const p = payload(rowsWithHours(Array(10).fill(10)), {
      scope: { periodPreset: "month", rangeFrom: "2026-01-01", rangeTo: "2026-01-31", exchange: "Bybit", origen: "Tag A", timeZone: TZ },
    });
    expect(p.scope).toEqual({
      periodPreset: "month", rangeFrom: "2026-01-01", rangeTo: "2026-01-31",
      exchange: "Bybit", origen: "Tag A", timeZone: TZ,
    });
    // A single-origen filter still carries its label's real name in the map.
    expect(p.tagMap["Tag A"]).toBe("tag-a-id");
  });

  it("skips the origen breakdown when a single tag is filtered", () => {
    const rows = Array.from({ length: 12 }, (_, i) => tagged(`t${i}`, "tag-a-id"));
    const p = payload(rows, {
      scope: { periodPreset: "all", rangeFrom: null, rangeTo: null, exchange: "ALL", origen: "Tag A", timeZone: TZ },
    });
    expect(p.byOrigen).toBeUndefined();
    expect(p.summary.n).toBe(12);
  });

  it("computes behavioral signals: revenge trading, fatigue and sizing asymmetry", () => {
    // Trade 1: losing trade closed at 10:00
    const t1 = position({
      id: "t1",
      openedAt: "2026-01-15T09:30:00Z",
      closedAt: "2026-01-15T10:00:00Z",
      netPnl: "-50",
      volume: "1000",
    });
    // Trade 2: opened at 10:05 (5 mins after loss -> revenge trade), loses again
    const t2 = position({
      id: "t2",
      openedAt: "2026-01-15T10:05:00Z",
      closedAt: "2026-01-15T10:20:00Z",
      netPnl: "-80",
      volume: "2000",
    });
    // Trade 3: normal winner later
    const t3 = position({
      id: "t3",
      openedAt: "2026-01-15T14:00:00Z",
      closedAt: "2026-01-15T14:30:00Z",
      netPnl: "100",
      volume: "1000",
    });
    const p = payload([t1, t2, t3]);
    expect(p.behavioralSignals.postLossReentry.n).toBe(1);
    expect(p.behavioralSignals.postLossReentry.winRatePct).toBe(0);
    expect(p.behavioralSignals.postLossReentry.totalPnl).toBe(-80);
    expect(p.behavioralSignals.sizing.avgWinVolume).toBe(1000);
    expect(p.behavioralSignals.sizing.avgLossVolume).toBe(1500);
    expect(p.behavioralSignals.sizing.lossToWinRatio).toBe(1.5);
    expect(p.behavioralSignals.whatIf.skipPostLossReentryPnl).toBe(50);
    expect(p.style.duration.avgWinMs).toBe(30 * 60 * 1000);
    expect(p.style.duration.avgWinHours).toBe(0.5);
  });

  it("computes drawdown, tail concentration, fees/funding, post-win reentry, streak sizing, benchmarks, and extra tag groups", () => {
    const setupGroup: TagGroup = {
      id: "g-setup",
      code: "setup",
      name: "Setup",
      sortOrder: 20,
      tags: [{ id: "tag-breakout", code: "breakout", name: "Breakout", sortOrder: 1, archivedAt: null }],
    };
    const rows = [
      position({ id: "1", openedAt: "2026-01-01T10:00:00Z", closedAt: "2026-01-01T11:00:00Z", realizedPnl: "100", netPnl: "90", fees: "8", funding: "2", volume: "1000", exchange: "Bybit", kind: "TRADE", tags: [{ groupId: "g-setup", groupCode: "setup", groupName: "Setup", tagId: "tag-breakout", tagName: "Breakout" }] }),
      // Post-win reentry within 15 min
      position({ id: "2", openedAt: "2026-01-01T11:05:00Z", closedAt: "2026-01-01T11:30:00Z", realizedPnl: "-30", netPnl: "-35", fees: "4", funding: "1", volume: "1500", exchange: "Bybit", kind: "TRADE" }),
      position({ id: "3", openedAt: "2026-01-02T10:00:00Z", closedAt: "2026-01-02T11:00:00Z", realizedPnl: "-40", netPnl: "-45", fees: "4", funding: "1", volume: "1500", exchange: "OKX", kind: "GRID_BOT" }),
      // After 2 consecutive losses -> volume 3000
      position({ id: "4", openedAt: "2026-01-03T10:00:00Z", closedAt: "2026-01-03T11:00:00Z", realizedPnl: "60", netPnl: "50", fees: "8", funding: "2", volume: "3000", exchange: "OKX", kind: "TRADE" }),
    ];
    const p = payload(rows, {
      tagGroups: [{ id: "g1", code: "origen", groupName: "Origen", name: "Origen", sortOrder: 10, tags: origenTags } as unknown as TagGroup, setupGroup],
      benchmarks: [{ key: "BTC", returnPct: 12.345, from: "2026-01-01", to: "2026-01-03" }],
    });

    expect(p.summary.grossPnl).toBe(90);
    expect(p.summary.totalFunding).toBe(6);
    expect(p.summary.profitFactor).toBe(1.75);
    expect(p.drawdown.maxUsd).toBe(80);
    expect(p.drawdown.currentUsd).toBe(30);
    expect(p.drawdown.maxPctOfStartCapital).toBe(8);
    expect(p.tailAndConcentration.pnlWithoutWorstTrade).toBe(105);
    expect(p.tailAndConcentration.largestLossPctOfCapital).toBe(4.5);
    expect(p.fees.totalFees).toBe(24);
    expect(p.fees.totalFunding).toBe(6);
    expect(p.fees.totalCosts).toBe(30);
    expect(p.fees.feeToGrossProfitPct).toBe(33.3);
    expect(p.behavioralSignals.postWinReentry.n).toBe(1);
    expect(p.behavioralSignals.postWinReentry.totalPnl).toBe(-35);
    expect(p.behavioralSignals.sizing.after2LossesSizeMultiplier).toBe(1.71);
    expect(p.behavioralSignals.whatIf.skipPostWinReentryPnl).toBe(95);
    expect(p.benchmarks).toEqual([{ key: "BTC", returnPct: 12.35, from: "2026-01-01", to: "2026-01-03" }]);
    expect(p.byExchange?.droppedBuckets).toBe(2);
    expect(p.byKind?.droppedBuckets).toBe(1);
    expect(p.byTagGroups).toHaveLength(1);
    expect(p.byTagGroups?.[0].group).toBe("Group A");
    expect(p.tagMap["Group A"]).toBe("g-setup");
    expect(p.tagMap["Tag A-1"]).toBe("tag-breakout");
    expect(p.tradesIncluded).toEqual({ total: 4, mode: "all" });
    expect(p.trades).toHaveLength(4);
    expect(p.trades?.[0].tags).toEqual(["Tag A-1"]);
    expect(p.trades?.[0].returnOnVolumePct).toBe(9);
    expect(p.trades?.[0].priceMovePct).toBe(10);
    expect(p.trades?.[0]).not.toHaveProperty("id");
    expect(p.bySession.minSample).toBe(MIN_COARSE_BUCKET_SAMPLE);
    expect(p.byDayType.minSample).toBe(MIN_COARSE_BUCKET_SAMPLE);
    expect(p.directionStyle.minSample).toBe(MIN_BUCKET_SAMPLE);
    expect(p.portfolioHeat.maxConcurrentOpen).toBe(1);
    expect(p.portfolioHeat.isolated?.n).toBe(4);
    expect(p.portfolioHeat.overlapping).toBeNull();
    expect(JSON.stringify(p)).not.toContain("Breakout");
    expect(JSON.stringify(p)).not.toContain("Setup");
  });

  it("keeps coarse weekday/weekend splits >= 3 and computes portfolioHeat concurrent overlaps", () => {
    const weekdayRows = Array.from({ length: 5 }, (_, i) =>
      // Thursday 2026-01-15: 3 isolated (12:00, 13:00, 14:00), 2 overlapping same-side LONGs (10:00..11:30)
      position({
        id: `wd-${i}`,
        openedAt: i < 2 ? "2026-01-15T10:00:00Z" : `2026-01-15T${10 + i}:00:00Z`,
        closedAt: i < 2 ? "2026-01-15T11:30:00Z" : `2026-01-15T${10 + i}:30:00Z`,
        netPnl: i === 0 ? "-20" : "15",
      }),
    );
    const weekendRows = Array.from({ length: 3 }, (_, i) =>
      // Saturday 2026-01-17: 3 concurrent overlapping LONGs all losing
      position({
        id: `we-${i}`,
        openedAt: "2026-01-17T10:00:00Z",
        closedAt: "2026-01-17T12:00:00Z",
        netPnl: "-30",
      }),
    );
    const p = payload([...weekdayRows, ...weekendRows]);
    expect(p.byDayType.buckets.map((b) => [b.dayType, b.n, b.totalPnl])).toEqual([
      ["weekday", 5, 40],
      ["weekend", 3, -90],
    ]);
    expect(p.portfolioHeat.maxConcurrentOpen).toBe(3);
    expect(p.portfolioHeat.overlapping?.n).toBe(5);
    expect(p.portfolioHeat.sameSideOverlap?.n).toBe(5);
    expect(p.portfolioHeat.isolated?.n).toBe(3);
  });

  it("switches to sampled mode with recentTrades, topLosers and topWinners when rows exceed MAX_INLINE_TRADES", () => {
    const many = Array.from({ length: MAX_INLINE_TRADES + 5 }, (_, i) =>
      position({
        id: `trade-${i}`,
        closedAt: `2026-01-${String((i % 28) + 1).padStart(2, "0")}T12:00:00Z`,
        netPnl: i === 2 ? "-500" : i === 5 ? "750" : String(i - 10),
      }),
    );
    const p = payload(many);
    expect(p.tradesIncluded).toEqual({ total: MAX_INLINE_TRADES + 5, mode: "sampled" });
    expect(p.trades).toBeUndefined();
    expect(p.recentTrades).toHaveLength(40);
    expect(p.topLosers?.[0].netPnl).toBe(-500);
    expect(p.topWinners?.[0].netPnl).toBe(750);
    expect(JSON.stringify(p)).not.toContain("trade-2");
  });
});

describe("formatCitationPath", () => {
  it("formats known paths into human-readable labels and falls back for unknown paths", () => {
    const t = i18n.getFixedT("en");
    expect(formatCitationPath("summary.totalPnl", t)).toBe("Net PnL");
    expect(formatCitationPath("byHour.buckets.3.winRatePct", t)).toBe("Hour bucket · win rate (%)");
    expect(formatCitationPath("trades.3.netPnl", t, "#4 BTC/USDT")).toBe("#4 BTC/USDT · PnL");
    expect(formatCitationPath("behavioralSignals.whatIf.skipPostLossReentryPnl", t)).toBe(
      "What-if: skip post-loss reentry",
    );
    expect(formatCitationPath("summary.madeUp.path", t)).toBe("summary.madeUp.path");
    expect(formatCitationPath("portfolioHeat.sameSideOverlap.winRatePct", t)).toBe(
      "Concurrency (sameSideOverlap) · win rate (%)",
    );
  });
});

describe("citationPositionsQuery", () => {
  const scope = {
    periodPreset: "month",
    rangeFrom: "2026-11-01",
    rangeTo: "2026-11-15",
    exchange: "ALL",
    origenLabel: null,
    timeZone: "UTC",
    sampleSize: 25,
  };

  it("maps grounded trade, pair, direction, exchange, and month citations to /positions params", () => {
    expect(
      citationPositionsQuery({ path: "trades.3.netPnl", value: -85.55, grounded: true, context: "#4 ETH/USDT" }, scope),
    ).toBe("from=2026-11-01&to=2026-11-15&symbol=ETH");
    expect(
      citationPositionsQuery({ path: "direction.long.winRatePct", value: 26.3, grounded: true }, scope),
    ).toBe("from=2026-11-01&to=2026-11-15&side=LONG");
    expect(
      citationPositionsQuery({ path: "capitalAndRisk.byExchange.0.capital", value: 26.55, grounded: true, context: "BingX" }, scope),
    ).toBe("from=2026-11-01&to=2026-11-15&exchange=BingX");
    expect(
      citationPositionsQuery({ path: "byMonth.0.pnl", value: -315.47, grounded: true, context: "2026-11" }, scope),
    ).toBe("from=2026-11-01&to=2026-11-30");
  });

  it("returns null for ungrounded or non-filterable citations", () => {
    expect(citationPositionsQuery({ path: "summary.totalPnl", value: -315.47, grounded: true }, scope)).toBeNull();
    expect(
      citationPositionsQuery({ path: "trades.3.netPnl", value: -85.55, grounded: false, context: "#4 ETH/USDT" }, scope),
    ).toBeNull();
  });
});

describe("clampScopeEndDate", () => {
  const now = new Date("2026-11-15T12:30:00Z");

  it("clamps a future month-end date to today in the user's time zone", () => {
    expect(clampScopeEndDate("2026-11-30", "2026-11-01", "Europe/Madrid", now)).toBe("2026-11-15");
  });

  it("keeps past ranges untouched and handles null", () => {
    expect(clampScopeEndDate("2026-10-31", "2026-10-01", "Europe/Madrid", now)).toBe("2026-10-31");
    expect(clampScopeEndDate(null, null, "Europe/Madrid", now)).toBeNull();
  });

  it("does not invert an explicitly future custom range", () => {
    expect(clampScopeEndDate("2026-12-31", "2026-12-01", "Europe/Madrid", now)).toBe("2026-12-31");
  });
});

describe("tag anonymization helpers", () => {
  it("labels follow tag sort order, not array order", () => {
    const labels = anonymizeTags(origenTags);
    expect(labels.get("tag-a-id")).toBe("Tag A");
    expect(labels.get("tag-b-id")).toBe("Tag B");
  });

  it("resolves labels back to real names, longest label first", () => {
    const names = { "Tag A": "Discrecional", "Tag AA": "Momentum" };
    expect(resolveTagLabels("Tag A y Tag AA", names)).toBe("Discrecional y Momentum");
  });
});
