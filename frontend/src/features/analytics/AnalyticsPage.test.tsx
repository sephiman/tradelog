import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { AnalyticsPage } from "./AnalyticsPage";
import { apiClient } from "@/api/client";
import type { DataSource } from "@/api/dataSources";
import type { RunningBots } from "@/api/bots";
import { ThemeProvider } from "@/lib/theme";
import i18n from "@/i18n";

vi.mock("@/api/client", () => ({ apiClient: { get: vi.fn() } }));
vi.mock("@/features/profiles/ActiveProfile", () => ({ useActiveProfile: () => ({ activeProfileId: "p1" }) }));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ user: { timeZone: "Europe/Madrid" } }) }));

const running: RunningBots = { fetchedAt: "2026-12-04T12:00:00Z", sources: 1, bots: [], failedSources: [] };

/** Answers the data-source list and the running-bots read; every other dashboard read fails quietly. */
function serve(kinds: DataSource["kind"][]) {
  const runningCalls = vi.fn();
  vi.mocked(apiClient.get).mockImplementation(async (url: string) => {
    if (url.endsWith("/data-sources")) {
      return { data: kinds.map((kind, i) => ({ id: `s${i}`, kind, label: kind, status: "ACTIVE" })) };
    }
    if (url.endsWith("/open-positions")) {
      return { data: { fetchedAt: "2026-12-04T12:00:00Z", sources: 1, positions: [], failedSources: [] } };
    }
    if (url.endsWith("/bots/running")) {
      runningCalls();
      return { data: running };
    }
    if (url.endsWith("/closed-summary") || url.endsWith("/exchanges") || url.endsWith("/groups")) return { data: [] };
    throw new Error(`not served: ${url}`);
  });
  return runningCalls;
}

function renderPage() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <ThemeProvider>
        <MemoryRouter>
          <AnalyticsPage />
        </MemoryRouter>
      </ThemeProvider>
    </QueryClientProvider>,
  );
}

const tab = (key: string) => screen.queryByRole("tab", { name: i18n.t(`analytics.tab.${key}`) });

beforeAll(async () => {
  await i18n.changeLanguage("en");
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe("dashboard open operations tab", () => {
  it("shows running bots only on their own tab, and reads them only once it opens", async () => {
    const runningCalls = serve(["PIONEX"]);
    renderPage();

    await waitFor(() => expect(tab("open")).toBeInTheDocument());
    fireEvent.click(tab("capital") as HTMLElement);
    expect(screen.queryByText(i18n.t("bots.title"))).not.toBeInTheDocument();
    expect(runningCalls).not.toHaveBeenCalled();

    fireEvent.click(tab("open") as HTMLElement);

    expect(await screen.findByText(i18n.t("bots.title"))).toBeInTheDocument();
    expect(await screen.findByText(i18n.t("bots.sinceStart"))).toBeInTheDocument();
    expect(runningCalls).toHaveBeenCalledTimes(1);
  });

  it("shows only open positions for a futures exchange with no bots", async () => {
    serve(["BINANCE_FUTURES"]);
    renderPage();

    fireEvent.click(await screen.findByRole("tab", { name: i18n.t("analytics.tab.open") }));

    expect(await screen.findByText(i18n.t("openPositions.title"))).toBeInTheDocument();
    expect(screen.queryByText(i18n.t("bots.title"))).not.toBeInTheDocument();
  });

  it("offers no open operations tab when no source can report them", async () => {
    serve(["JOURNAL_CSV"]);
    renderPage();

    await waitFor(() => expect(apiClient.get).toHaveBeenCalledWith("/profiles/p1/data-sources"));
    await screen.findByRole("tab", { name: i18n.t("analytics.tab.capital") });
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(tab("open")).not.toBeInTheDocument();
  });
});
