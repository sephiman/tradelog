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

describe("dashboard bots tab", () => {
  it("shows running bots only on their own tab, and reads them only once it opens", async () => {
    const runningCalls = serve(["PIONEX"]);
    renderPage();

    await waitFor(() => expect(tab("bots")).toBeInTheDocument());
    fireEvent.click(tab("capital") as HTMLElement);
    expect(screen.queryByText(i18n.t("bots.title"))).not.toBeInTheDocument();
    expect(runningCalls).not.toHaveBeenCalled();

    fireEvent.click(tab("bots") as HTMLElement);

    expect(await screen.findByText(i18n.t("bots.title"))).toBeInTheDocument();
    expect(await screen.findByText(i18n.t("bots.sinceStart"))).toBeInTheDocument();
    expect(runningCalls).toHaveBeenCalledTimes(1);
  });

  it("offers no bots tab for a profile without a bot venue", async () => {
    serve(["BINANCE_FUTURES"]);
    renderPage();

    await waitFor(() => expect(apiClient.get).toHaveBeenCalledWith("/profiles/p1/data-sources"));
    expect(tab("capital")).toBeInTheDocument();
    expect(tab("bots")).not.toBeInTheDocument();
  });
});
