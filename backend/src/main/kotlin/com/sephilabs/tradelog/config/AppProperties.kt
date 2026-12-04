// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "app")
data class AppProperties(
    val security: Security = Security(),
    val registration: Registration = Registration(),
    val bootstrap: Bootstrap = Bootstrap(),
    val publicUrl: String = "",
    val mail: Mail = Mail(),
    val passwordReset: PasswordReset = PasswordReset(),
    val emailChange: EmailChange = EmailChange(),
    val crypto: Crypto = Crypto(),
    val sync: Sync = Sync(),
    val connectors: Connectors = Connectors(),
    val capital: Capital = Capital(),
    val benchmark: Benchmark = Benchmark(),
    val ai: Ai = Ai(),
) {
    data class Security(
        val cookieSecure: Boolean = true,
        val loginRate: LoginRate = LoginRate(),
        val importRate: ImportRate = ImportRate(),
    )

    data class LoginRate(
        val perMinute: Long = 5,
        val perHour: Long = 20,
    )

    data class ImportRate(
        val perHour: Long = 20,
    )

    data class Registration(
        val mode: RegistrationMode = RegistrationMode.OPEN,
    )

    enum class RegistrationMode { OPEN, INVITE_ONLY, CLOSED }

    data class Bootstrap(
        val adminEmail: String = "",
        val adminPassword: String = "",
    )

    /** Optional SMTP group, resolved into an `SmtpSettings` by `MailConfig`. A blank host, username,
     *  password or from address (or a blank [publicUrl]) keeps every mail-backed path hidden rather
     *  than half-enabled. */
    data class Mail(
        val host: String = "",
        val port: Int = 587,
        val username: String = "",
        val password: String = "",
        val startTls: Boolean = true,
        val from: String = "",
        val timeoutMs: Long = 10000,
    )

    data class PasswordReset(
        val ttlMinutes: Long = 60,
        val perHourPerEmail: Long = 3,
        val perHourPerIp: Long = 10,
    )

    data class EmailChange(
        val ttlMinutes: Long = 60,
        val perHourPerUser: Long = 3,
    )

    data class Crypto(
        // Base64-encoded AES key (16/24/32 bytes) for encrypting exchange API credentials at rest.
        val key: String = "",
    )

    data class Sync(
        val rate: SyncRate = SyncRate(),
        val executor: SyncExecutor = SyncExecutor(),
        // 0 = backfill as far back as each exchange API allows.
        val maxBackfillDays: Long = 0,
        // Incremental fetches start this many days *before* the close-time watermark so a position
        // opened before the last sync but closed after it is still re-fetched (its opening fills are
        // needed for BingX reconstruction; Bitunix filters by open time). Upserts are idempotent, so
        // the overlap only re-scans already-synced positions. Bounds the gap to positions held open
        // longer than this; raise it if you hold positions open for longer.
        val overlapDays: Long = 30,
        val schedule: SyncSchedule = SyncSchedule(),
    )

    data class SyncSchedule(
        // Daily background sweep that keeps every ACTIVE API source current without a login.
        val enabled: Boolean = true,
        // Quartz-style cron (seconds field first); evaluated in the JVM's time zone.
        val cron: String = "0 0 4 * * *",
        // Delay between successive sources so the sweep trickles well under the per-exchange quota.
        val spacingMs: Long = 3000,
    )

    /**
     * Throttles sync **runs** per exchange, not HTTP calls — one run makes many calls, and each
     * connector paces those itself against its venue's documented quota. So this is uniform across
     * venues: it exists to stop a backlog of user-triggered syncs from stacking up on one exchange.
     */
    data class SyncRate(
        val perMinute: Long = 30,
    )

    data class SyncExecutor(
        val corePoolSize: Int = 2,
        val maxPoolSize: Int = 4,
        val queueCapacity: Int = 100,
    )

    data class Capital(
        val snapshot: CapitalSnapshotSchedule = CapitalSnapshotSchedule(),
        val balance: CapitalBalanceSchedule = CapitalBalanceSchedule(),
    )

    data class CapitalBalanceSchedule(
        // Reads venue balances for profiles that opted in; runs before the snapshot recompute.
        val enabled: Boolean = true,
        val cron: String = "0 10 * * * *",
    )

    data class CapitalSnapshotSchedule(
        // Background job that materializes AUTO capital snapshots on each profile's cadence days.
        val enabled: Boolean = true,
        // Quartz-style cron (seconds field first); hourly because day boundaries are per-user
        // time zones, so a user's "new day" can begin at any server hour. Idempotent re-runs.
        val cron: String = "0 20 * * * *",
    )

    /**
     * Benchmark price history behind the Monthly ROI comparison lines. Both providers are keyless
     * public market-data endpoints, and neither is an exchange connector: benchmarks are global
     * reference data, unrelated to any user's trades or credentials.
     */
    data class Benchmark(
        val yahoo: YahooEndpoint = YahooEndpoint(),
        val binance: BenchmarkEndpoint = BenchmarkEndpoint("https://api.binance.com", minRequestIntervalMs = 300),
        // How far back the first fill reaches. Also the floor the daily gap-fill extends the head
        // down to, so an already-filled series never re-pulls history.
        val historyLookbackDays: Long = 3650,
        // Bootstrap missing history at startup (off in tests, so no test makes provider HTTP calls).
        val backfillOnStart: Boolean = true,
        val schedule: BenchmarkSchedule = BenchmarkSchedule(),
    )

    data class BenchmarkSchedule(
        val enabled: Boolean = true,
        // Quartz-style cron (seconds field first). Nightly is ample for daily closes; it runs
        // before the sync sweep so a fresh benchmark day is in place by the time anyone looks.
        val cron: String = "0 30 3 * * *",
    )

    data class BenchmarkEndpoint(
        val baseUrl: String = "",
        val timeoutMs: Long = 10000,
        // Delay after each benchmark's fetch, keeping a full sweep well under any rate limiting.
        val minRequestIntervalMs: Long = 1000,
    )

    /** Yahoo's chart API, which mirrors across two hosts; a transport failure retries on the second. */
    data class YahooEndpoint(
        val baseUrl: String = "https://query1.finance.yahoo.com",
        val fallbackBaseUrl: String = "https://query2.finance.yahoo.com",
        val timeoutMs: Long = 10000,
        val minRequestIntervalMs: Long = 1500,
    )

    data class Connectors(
        val bitunix: ExchangeEndpoint = ExchangeEndpoint("https://fapi.bitunix.com"),
        val bingx: ExchangeEndpoint = ExchangeEndpoint("https://open-api.bingx.com"),
        val bitmart: ExchangeEndpoint = ExchangeEndpoint("https://api-cloud-v2.bitmart.com"),
        val binance: ExchangeEndpoint = ExchangeEndpoint("https://fapi.binance.com"),
        val bybit: ExchangeEndpoint = ExchangeEndpoint("https://api.bybit.com"),
        val okx: ExchangeEndpoint = ExchangeEndpoint("https://www.okx.com"),
        val bitget: ExchangeEndpoint = ExchangeEndpoint("https://api.bitget.com"),
        /** Kraken's futures platform lives on its own host, separate from Kraken spot. */
        val kraken: ExchangeEndpoint = ExchangeEndpoint("https://futures.kraken.com"),
        val krakenSpot: ExchangeEndpoint = ExchangeEndpoint("https://api.kraken.com"),
        val gateio: ExchangeEndpoint = ExchangeEndpoint("https://api.gateio.ws"),
        val mexc: ExchangeEndpoint = ExchangeEndpoint("https://contract.mexc.com"),
        val kucoin: ExchangeEndpoint = ExchangeEndpoint("https://api-futures.kucoin.com"),
        val toobit: ExchangeEndpoint = ExchangeEndpoint("https://api.toobit.com"),
        val pionex: ExchangeEndpoint = ExchangeEndpoint("https://api.pionex.com"),
        /** Coinbase International perpetuals on the Deribit/Starbase gateway (JSON-RPC 2.0). */
        val coinbaseFutures: ExchangeEndpoint = ExchangeEndpoint("https://drb.coinbase.com"),
        /** Coinbase Advanced Trade v3 REST (EU / CFM futures). */
        val coinbaseEu: ExchangeEndpoint = ExchangeEndpoint("https://api.coinbase.com"),
        val hyperliquid: ExchangeEndpoint = ExchangeEndpoint("https://api.hyperliquid.xyz"),
        val aster: ExchangeEndpoint = ExchangeEndpoint("https://fapi.asterdex.com"),
        val lighter: ExchangeEndpoint = ExchangeEndpoint("https://mainnet.zklighter.elliot.ai"),
        /** GRVT trade API; authentication uses the separate edge.grvt.io endpoint. */
        val grvt: ExchangeEndpoint = ExchangeEndpoint("https://trades.grvt.io"),
    )

    data class ExchangeEndpoint(
        val baseUrl: String = "",
        val timeoutMs: Long = 10000,
    )

    /** Optional OpenAI-compatible chat-completions provider for the AI style analysis; resolved into an
     *  `AiProviderSettings` by `AiConfig`. No key keeps the whole feature absent (as with SMTP). */
    data class Ai(
        val baseUrl: String = DEFAULT_AI_BASE_URL,
        val apiKey: String = "",
        val model: String = DEFAULT_AI_MODEL,
        // One full-dashboard analysis took tens of seconds against slow providers in testing.
        val timeoutMs: Long = 120000,
    )
}

const val DEFAULT_AI_BASE_URL = "https://opencode.ai/zen/go/v1"
// deepseek-v4-flash answers 410 ModelDeprecated (2026-10-26); the default is its successor.
const val DEFAULT_AI_MODEL = "deepseek-v4.1-flash"
