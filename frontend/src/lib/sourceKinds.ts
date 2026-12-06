import type { SourceKind } from "@/api/positions";

/** Per-kind facts the UI needs, mirroring the backend's `SourceKind`. Order = dropdown order. */
export const SOURCE_KINDS: readonly SourceKind[] = [
  "BITUNIX",
  "BINGX",
  "BITMART",
  "BINANCE_FUTURES",
  "BYBIT",
  "OKX",
  "BITGET",
  "BITGET_CLASSIC",
  "KRAKEN_FUTURES",
  "KRAKEN_SPOT",
  "GATEIO_FUTURES",
  "MEXC_FUTURES",
  "KUCOIN_FUTURES",
  "TOOBIT",
  "PIONEX",
  "COINBASE_FUTURES",
  "COINBASE_EU_FUTURES",
  "HYPERLIQUID",
  "ASTER",
  "LIGHTER",
  "GRVT",
  "QUANTFURY",
  "JOURNAL_CSV",
];

/** The two sources with no API: updated by uploading a file, never by sync. */
const FILE_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["QUANTFURY", "JOURNAL_CSV"]);

/** REST API sources: they hold encrypted credentials and sync incrementally. */
export const isApiKind = (kind: SourceKind): boolean => !FILE_KINDS.has(kind);

/** Venues needing an API passphrase. Mirrors `SourceKind.requiresPassphrase`. */
const PASSPHRASE_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["OKX", "BITGET", "BITGET_CLASSIC", "KUCOIN_FUTURES"]);

export const needsPassphrase = (kind: SourceKind): boolean => PASSPHRASE_KINDS.has(kind);

/** Venues where the primary credential is a wallet address and no secret is stored. */
const WALLET_ADDRESS_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["HYPERLIQUID"]);

export const isWalletAddressKind = (kind: SourceKind): boolean => WALLET_ADDRESS_KINDS.has(kind);

/** Venues where the primary credential is a read-only token and no secret is stored. */
const READ_ONLY_TOKEN_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["LIGHTER"]);

export const isReadOnlyTokenKind = (kind: SourceKind): boolean => READ_ONLY_TOKEN_KINDS.has(kind);

/** Venues where the API secret is optional. */
const OPTIONAL_SECRET_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["HYPERLIQUID", "LIGHTER", "GRVT"]);

export const needsSecret = (kind: SourceKind): boolean => !OPTIONAL_SECRET_KINDS.has(kind);

/** Venues that accept an optional sub-account or signer address in the passphrase field. */
const OPTIONAL_PASSPHRASE_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["ASTER", "GRVT"]);

export const hasOptionalPassphrase = (kind: SourceKind): boolean => OPTIONAL_PASSPHRASE_KINDS.has(kind);

/** Venues whose running bots can be read on demand. Mirrors the backend's `RunningBotConnector` implementations. */
const RUNNING_BOT_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>(["PIONEX"]);

export const hasRunningBots = (kind: SourceKind): boolean => RUNNING_BOT_KINDS.has(kind);

/** Futures venues that can report their open positions. Mirrors the backend's `OpenPositionConnector` implementations. */
const OPEN_POSITION_KINDS: ReadonlySet<SourceKind> = new Set<SourceKind>([
  "BITUNIX",
  "BINGX",
  "BINANCE_FUTURES",
  "BYBIT",
  "OKX",
  "BITGET",
  "BITGET_CLASSIC",
  "KRAKEN_FUTURES",
  "GATEIO_FUTURES",
  "MEXC_FUTURES",
  "KUCOIN_FUTURES",
  "TOOBIT",
  "PIONEX",
  "COINBASE_FUTURES",
  "COINBASE_EU_FUTURES",
  "HYPERLIQUID",
  "ASTER",
  "LIGHTER",
  "GRVT",
]);

export const hasOpenPositions = (kind: SourceKind): boolean => OPEN_POSITION_KINDS.has(kind);

/**
 * The platform each key comes from, which is why several say "Futures". NOT the backend's
 * `venueLabel` — that is the shorter venue identity capital and ROI group by ("Binance", "KuCoin").
 */
export const SOURCE_LABELS: Record<SourceKind, string> = {
  BITUNIX: "Bitunix",
  BINGX: "BingX",
  BITMART: "BitMart",
  BINANCE_FUTURES: "Binance Futures",
  BYBIT: "Bybit",
  OKX: "OKX",
  BITGET: "Bitget",
  BITGET_CLASSIC: "Bitget Classic",
  KRAKEN_FUTURES: "Kraken Futures",
  KRAKEN_SPOT: "Kraken Spot",
  GATEIO_FUTURES: "Gate.io Futures",
  MEXC_FUTURES: "MEXC Futures",
  KUCOIN_FUTURES: "KuCoin Futures",
  TOOBIT: "Toobit",
  PIONEX: "Pionex",
  COINBASE_FUTURES: "Coinbase Futures",
  COINBASE_EU_FUTURES: "Coinbase EU Futures",
  HYPERLIQUID: "Hyperliquid",
  ASTER: "Aster",
  LIGHTER: "Lighter",
  GRVT: "GRVT",
  QUANTFURY: "Quantfury",
  JOURNAL_CSV: "Journal CSV",
};

/** Venues closing, as an ISO date. Mirrors `SourceKind.retiredAt`; nothing is ever deleted. */
const RETIRES_ON: Partial<Record<SourceKind, string>> = {
  BITMART: "2026-08-26",
};

export interface Retirement {
  /** ISO date the venue closes. */
  date: string;
  /** True once that date has passed: warn beforehand, state the fact afterwards. */
  closed: boolean;
}

export function retirementOf(kind: SourceKind, now: Date = new Date()): Retirement | null {
  const date = RETIRES_ON[kind];
  if (!date) return null;
  return { date, closed: now >= new Date(`${date}T00:00:00Z`) };
}
