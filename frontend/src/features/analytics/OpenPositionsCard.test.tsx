import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { OpenPositionsCard } from "./OpenPositionsCard";
import { apiClient } from "@/api/client";
import type { OpenPosition, OpenPositions } from "@/api/openPositions";
import type { DataSource } from "@/api/dataSources";
import { fmtUsd } from "@/lib/format";
import i18n from "@/i18n";

vi.mock("@/api/client", () => ({ apiClient: { get: vi.fn() } }));

const source = (kind: DataSource["kind"]) => ({ id: "s1", kind, label: "BingX main", status: "ACTIVE" }) as DataSource;

const position = (patch: Partial<OpenPosition> = {}): OpenPosition => ({
  sourceId: "s1",
  sourceLabel: "BingX main",
  exchange: "BingX",
  symbol: "BTC/USDT",
  side: "LONG",
  openedAt: "2026-12-04T10:00:00Z",
  currency: "USDT",
  qty: "0.01",
  entryPrice: "95000",
  markPrice: "96000",
  unrealizedPnl: "10",
  leverage: "10",
  margin: "95",
  liquidationPrice: "86000",
  ...patch,
});

const answer = (positions: OpenPosition[], patch: Partial<OpenPositions> = {}): OpenPositions => ({
  fetchedAt: "2026-12-04T12:00:00Z",
  sources: 1,
  positions,
  failedSources: [],
  ...patch,
});

/** Serves the data-source list and one open-positions answer per call, in order. */
function serve(sources: DataSource[], ...answers: OpenPositions[]) {
  const reads = vi.fn();
  vi.mocked(apiClient.get).mockImplementation(async (url: string) => {
    if (url.endsWith("/data-sources")) return { data: sources };
    reads();
    return { data: answers[Math.min(reads.mock.calls.length, answers.length) - 1] };
  });
  return reads;
}

function renderCard(exchange = "ALL") {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <OpenPositionsCard profileId="p1" exchange={exchange} />
    </QueryClientProvider>,
  );
}

beforeAll(async () => {
  await i18n.changeLanguage("en");
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe("open positions card", () => {
  it("shows each position's unrealized PnL, return on margin and how long it has been open", async () => {
    serve([source("BINGX")], answer([position()]));

    renderCard();

    const row = (await screen.findByText("BTC/USDT")).closest("tr") as HTMLElement;
    expect(within(row).getByText(fmtUsd("10", { sign: true }))).toBeInTheDocument();
    expect(within(row).getByText("10.53%")).toBeInTheDocument();
    expect(within(row).getByText("2h")).toBeInTheDocument();
    expect(within(row).getByText(i18n.t("openPositions.side.LONG"))).toBeInTheDocument();
  });

  it("asks the exchanges again only when Refresh is pressed", async () => {
    const reads = serve([source("BINGX")], answer([position()]), answer([position({ unrealizedPnl: "-4" })]));

    renderCard();
    await screen.findByText(fmtUsd("10", { sign: true }));
    expect(reads).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: i18n.t("openPositions.refresh") }));

    expect(await screen.findByText(fmtUsd("-4"))).toBeInTheDocument();
    expect(reads).toHaveBeenCalledTimes(2);
  });

  it("keeps only the selected exchange's positions", async () => {
    serve([source("BINGX")], answer([position(), position({ exchange: "Bitunix", symbol: "ETH/USDT" })]));

    renderCard("Bitunix");

    expect(await screen.findByText("ETH/USDT")).toBeInTheDocument();
    expect(screen.queryByText("BTC/USDT")).not.toBeInTheDocument();
  });

  it("names a source whose read failed", async () => {
    serve([source("BINGX")], answer([], { failedSources: ["BingX main"] }));

    renderCard();

    expect(await screen.findByText(i18n.t("openPositions.failed", { sources: "BingX main" }))).toBeInTheDocument();
  });

  it("stays hidden and never calls the exchanges without a futures venue", async () => {
    const reads = serve([source("PIONEX")]);

    renderCard();

    await vi.waitFor(() => expect(apiClient.get).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(screen.queryByText(i18n.t("openPositions.title"))).not.toBeInTheDocument();
    expect(reads).not.toHaveBeenCalled();
  });
});
