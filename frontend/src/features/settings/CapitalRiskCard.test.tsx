import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { CapitalRiskCard } from "./CapitalRiskCard";
import { useBackfillSnapshots, useCapital, useFetchBalances, useUpdateCapitalSettings } from "@/api/capital";
import type { CapitalOverview } from "@/api/capital";
import i18n from "@/i18n";

vi.mock("@/api/capital", () => ({
  useCapital: vi.fn(),
  useUpdateCapitalSettings: vi.fn(),
  useBackfillSnapshots: vi.fn(),
  useFetchBalances: vi.fn(),
}));

const overview = (patch: Partial<CapitalOverview> = {}): CapitalOverview => ({
  entries: [],
  total: "0",
  riskPercents: { pct1: "1", pct2: "2" },
  snapshotFrequency: "DAILY",
  fetchExchangeBalances: false,
  balanceExchanges: ["Binance", "Bybit"],
  knownExchanges: ["Binance", "Bybit"],
  hasAnchors: true,
  timeZone: "Europe/Madrid",
  ...patch,
});

const update = vi.fn();
const fetchNow = vi.fn();

function renderCard(data: CapitalOverview) {
  vi.mocked(useCapital).mockReturnValue({ data } as unknown as ReturnType<typeof useCapital>);
  vi.mocked(useUpdateCapitalSettings).mockReturnValue({ mutate: update, isPending: false } as unknown as ReturnType<
    typeof useUpdateCapitalSettings
  >);
  vi.mocked(useBackfillSnapshots).mockReturnValue({ mutate: vi.fn(), isPending: false } as unknown as ReturnType<
    typeof useBackfillSnapshots
  >);
  vi.mocked(useFetchBalances).mockReturnValue({ mutate: fetchNow, isPending: false } as unknown as ReturnType<
    typeof useFetchBalances
  >);
  render(
    <MemoryRouter>
      <CapitalRiskCard profileId="p1" />
    </MemoryRouter>,
  );
}

beforeAll(async () => {
  await i18n.changeLanguage("en");
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe("capital & risk card", () => {
  it("saves the opt-in to read balances from exchanges", () => {
    renderCard(overview());

    fireEvent.click(screen.getByRole("checkbox", { name: i18n.t("settings.capital.balances.enable") }));
    fireEvent.click(screen.getByRole("button", { name: i18n.t("common.save") }));

    expect(update).toHaveBeenCalledWith(expect.objectContaining({ fetchExchangeBalances: true }));
  });

  it("lists the venues that can report a balance and fetches them on demand", () => {
    renderCard(overview({ fetchExchangeBalances: true }));

    expect(screen.getByRole("checkbox", { name: i18n.t("settings.capital.balances.enable") })).toBeChecked();
    expect(screen.getByText(i18n.t("settings.capital.balances.venues", { venues: "Binance, Bybit" }))).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: i18n.t("settings.capital.balances.fetchNow") }));

    expect(fetchNow).toHaveBeenCalled();
  });

  it("disables fetching when no connected exchange can report a balance", () => {
    renderCard(overview({ balanceExchanges: [] }));

    expect(screen.getByText(i18n.t("settings.capital.balances.noVenues"))).toBeInTheDocument();
    expect(screen.getByRole("button", { name: i18n.t("settings.capital.balances.fetchNow") })).toBeDisabled();
  });
});
