import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { RunningBotsCard } from "./RunningBotsCard";
import { apiClient } from "@/api/client";
import type { RunningBot, RunningBots } from "@/api/bots";
import type { DataSource } from "@/api/dataSources";
import { fmtUsd } from "@/lib/format";
import i18n from "@/i18n";

vi.mock("@/api/client", () => ({ apiClient: { get: vi.fn() } }));

const pionexSource = { id: "s1", kind: "PIONEX", label: "Pionex main", status: "ACTIVE" } as DataSource;

const bot = (patch: Partial<RunningBot> = {}): RunningBot => ({
  botId: "h1",
  sourceId: "s1",
  sourceLabel: "Pionex main",
  exchange: "Pionex",
  type: "CROSS_FUTURES_GRID",
  symbol: "BTC/USDT",
  direction: "BOTH",
  startedAt: "2026-12-01T12:00:00Z",
  name: null,
  currency: "USDT",
  investment: "1000",
  profit: "42.5",
  gridProfit: "40",
  volume: "85000",
  fees: "3.2",
  leverage: "5",
  ...patch,
});

/** Serves the data-source list and one running-bots answer per call, in order. */
function serve(sources: DataSource[], ...answers: RunningBots[]) {
  const runningCalls = vi.fn();
  vi.mocked(apiClient.get).mockImplementation(async (url: string) => {
    if (url.endsWith("/data-sources")) return { data: sources };
    runningCalls();
    return { data: answers[Math.min(runningCalls.mock.calls.length, answers.length) - 1] };
  });
  return runningCalls;
}

function renderCard(exchange = "ALL") {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <RunningBotsCard profileId="p1" exchange={exchange} />
    </QueryClientProvider>,
  );
}

const answer = (bots: RunningBot[], patch: Partial<RunningBots> = {}): RunningBots => ({
  fetchedAt: "2026-12-04T12:00:00Z",
  sources: 1,
  bots,
  failedSources: [],
  ...patch,
});

beforeAll(async () => {
  await i18n.changeLanguage("en");
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe("running bots card", () => {
  it("shows each running bot's profit, ROI, volume and how long it has run", async () => {
    serve([pionexSource], answer([bot()]));

    renderCard();

    const row = (await screen.findByText("BTC/USDT")).closest("tr") as HTMLElement;
    expect(within(row).getByText(fmtUsd("42.5", { sign: true }))).toBeInTheDocument();
    expect(within(row).getByText("4.25%")).toBeInTheDocument();
    expect(within(row).getByText(fmtUsd("85000"))).toBeInTheDocument();
    expect(within(row).getByText("3d")).toBeInTheDocument();
    expect(within(row).getByText(i18n.t("bots.type.CROSS_FUTURES_GRID"))).toBeInTheDocument();
  });

  it("asks the exchange again only when Refresh is pressed", async () => {
    const runningCalls = serve(
      [pionexSource],
      answer([bot()]),
      answer([bot({ profit: "50" })], { fetchedAt: "2026-12-04T13:00:00Z" }),
    );

    renderCard();
    await screen.findByText(fmtUsd("42.5", { sign: true }));
    expect(runningCalls).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: i18n.t("bots.refresh") }));

    expect(await screen.findByText(fmtUsd("50", { sign: true }))).toBeInTheDocument();
    expect(runningCalls).toHaveBeenCalledTimes(2);
  });

  it("shows a dash, not zero, when the exchange reports no profit for the bot type", async () => {
    serve([pionexSource], answer([bot({ type: "FUTURES_GRID", direction: "NEUTRAL", profit: null, volume: null })]));

    renderCard();

    const dash = await screen.findByTitle(i18n.t("bots.notReported"));
    expect(dash).toHaveTextContent("—");
    expect(screen.queryByText(fmtUsd("0"))).not.toBeInTheDocument();
  });

  it("names a source whose read failed", async () => {
    serve([pionexSource], answer([], { failedSources: ["Pionex old key"] }));

    renderCard();

    expect(await screen.findByText(i18n.t("bots.failed", { sources: "Pionex old key" }))).toBeInTheDocument();
  });

  it("stays hidden and never calls the exchange for a profile without a bot venue", async () => {
    const runningCalls = serve([{ ...pionexSource, kind: "BINANCE_FUTURES" } as DataSource]);

    renderCard();

    await waitFor(() => expect(apiClient.get).toHaveBeenCalled());
    expect(screen.queryByText(i18n.t("bots.title"))).not.toBeInTheDocument();
    expect(runningCalls).not.toHaveBeenCalled();
  });
});
