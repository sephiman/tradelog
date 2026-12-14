# tradelog

A self-hosted, multi-user, multi-profile **crypto-futures trading journal**. It syncs your **closed
positions** over REST from **Binance**, **Bybit**, **OKX**, **Bitget** (UTA and classic), **Bitunix**,
**BingX**, **BitMart**, **Kraken Futures**, **Kraken spot**, **Gate.io**, **MEXC**,
**KuCoin Futures**, **Toobit**, **Coinbase** (global Deribit gateway and EU/CFM v3 REST),
**Hyperliquid**, **Aster**, **Lighter** and **GRVT**, imports closed trading bots and hand-placed futures from **Pionex**, imports **Quantfury**
from its exported **PDF** "Trading History Report" and anything else from a **canonical Journal CSV**,
organises everything by **profiles** (personal trading and bot strategies), and lets you annotate
positions to analyse how you trade.

By **Sephilabs**. Licensed under **AGPL-3.0-only** (see [LICENSE](LICENSE)) — its network clause means
anyone running a modified version as a network service must publish the source.

> Infrastructure, auth, and tech stack mirror the sibling **shared-ledger** project; this is a
> separate, independent app and database.

## Contents

- [Features](#features)
- [How it works](#how-it-works)
- [Tech stack](#tech-stack)
- [Running it](#running-it)
  - [Password reset & email change by mail (SMTP)](#password-reset--email-change-by-mail-smtp)
  - [AI trading-style analysis](#ai-trading-style-analysis)
- [Connecting your accounts](#connecting-your-accounts)
  - [Exchanges (API)](#exchanges-api)
  - [Quantfury (PDF import)](#quantfury-pdf-import)
  - [Journal CSV import](#journal-csv-import)
- [Development](#development)
- [Status & caveats](#status--caveats)

## Features

- **Profiles** (`PERSONAL` / `BOT`), each owning its own data sources (1:N). Profiles are private to
  one user and never shared. Each bot strategy lives on its own sub-account / API key.
- **Twenty-three sources behind one connector abstraction** — adding a source is a new module, not a core
  change. Every exchange falls into one of two shapes, and each shape's hard-won logic lives in one
  shared base class rather than in each connector:
  - **Closed-position venues** — the exchange serves finished positions with realized PnL, so each row
    maps 1:1 and every figure comes from the venue: **Bitunix** (full history since the account was
    opened), **OKX**, **Bitget** (both the Unified Trading Account v3 API and the pre-UTA classic v2 —
    the keys are not interchangeable, so they are separate sources), **Gate.io** (PnL arrives already
    split into trading result, funding and fees — the cleanest payload of the lot), **MEXC**,
    **KuCoin Futures**, **Toobit** (sizes in contracts, scaled by its public contract multiplier),
    **GRVT** (position history with leverage when reported).
  - **Fill-reconstruction venues** — the exchange exposes only fills, which are pulled over time
    windows and folded into flat-to-flat positions: **Binance** (funding included), **Bybit** (funding
    included, ~2 years deep), **BingX**, **BitMart**, **Kraken Futures**, **Kraken spot**,
    **Coinbase** (both the global Deribit gateway and the EU/CFM v3 REST; PnL derived from leg prices),
    **Hyperliquid** (address-only, USDC perpetuals), **Aster** (V1 HMAC or V3 Pro API Agent signing),
    **Lighter** (read-only token).
  - **Bot venues** — **Pionex**: each finished trading bot (futures grid, cross-margin futures grid,
    spot grid) becomes one grid run with Pionex's profit, fees and funding. The same source also
    imports hand-placed USDT-M perpetuals, with PnL derived (see the Pionex notes below).
  - **Quantfury** — parses the exported **PDF**; no public API.
  - **Journal CSV** — manual import in tradelog's canonical format, for hand-kept journals or dead
    exchanges.
- **Read-only API keys only**, everywhere. **OKX**, **Bitget** and **KuCoin Futures** also need the API
  **passphrase** you chose when creating the key; it is encrypted at rest exactly like the secret and
  never sent back to the browser. **Aster** accepts an optional V3 Pro API Agent signer address, and
  **GRVT** accepts an optional sub-account ID. **Hyperliquid** needs only a wallet address; **Lighter**
  needs only a read-only token.
- **Platforms that hold separate money are separate venues.** "Kraken Futures" and "Kraken" (spot) are
  distinct — different API domains, authentication and accounts — as are "Bitget" and "Bitget Classic",
  so each keeps its own capital history and ROI instead of being merged into one balance.
- **Canonical positions** are *flat-to-flat*: from net exposure leaving zero until it returns to zero
  is one position — scaling in/out within that lifecycle stays a single position.
- **Realized PnL, fees and funding are stored separately and summably** (USDT for now), never
  consolidated — leaving room for future currency conversion and breakdowns.
- **Incremental, idempotent sync** keyed by `(data source, external id)`; overlapping windows never
  duplicate, and the first connect backfills as far back as each source allows (Bitunix from account
  opening, **BingX only ~30 days**, Quantfury whatever the PDF holds — see
  [How far back each source goes](#how-far-back-each-source-goes)). Triggers:
  automatic **on login** (async, rate-limited per exchange), a **nightly scheduled sweep** of every
  active API source (default 04:00, `SYNC_SCHEDULE_CRON`), **manual** (per source or all), and the
  **Quantfury PDF upload**.
- **Open operations** (dashboard tab, shown when a profile has a source that can report live state):
  two cards read straight from the exchanges, when the tab first opens and afterwards only when you
  press **Refresh** — nothing is polled or stored, and the Period and Origin filters do not apply
  (Exchange does). A source whose read fails is named on its card; the others still show.
  - **Running bots** (**Pionex**): pair, type, direction, leverage, how long each has run, investment,
    profit, ROI, grid profit and volume — every figure the bot's **total since it started** — with a
    total for USDT/USDC bots. Figures are Pionex's own: realized profit for cross-margin futures grids,
    profit including the floating result for spot grids; a figure Pionex does not report shows "—".
  - **Open positions** (every futures API source except the closed BitMart; for Pionex, the
    hand-placed futures — its bots are shown above): symbol, side, leverage, how long it has been open, size in base units, entry and
    mark price, margin, the exchange's own **unrealized PnL**, return on margin (ROE) and liquidation
    price, with totals for USDT/USDC/USD positions. A field an exchange does not report shows "—".
- **Manual entry**: **Add by hand** on the Positions page records what no API serves — a venue that is
  gone, or a **futures grid bot** (BingX runs those in a separate Strategy account its API does not
  expose). Two forms behind one button:
  - **Trade** — the Journal CSV's columns as a form. Position size can be typed as a **notional value**
    instead of a quantity (the toggle beside the field); the quantity is derived from it and the entry
    price, and remains what is stored. Leave *Realized PnL* blank and it comes from the leg prices.
  - **Grid bot** — six fields (symbol, side, exchange, opened, closed, one PnL figure) plus a collapsed
    section for the rest. The **Net ⇄ Gross** switch takes whichever figure the exchange showed
    (*Total profit* is net, *Realized PnL* is gross) and derives the other from the fees and funding.
    A **volume calculator** turns matched orders × size per grid × reference price into traded volume
    (×2, since each matched order is a buy and a sell — the convention the Volume statistic already
    uses); left empty, the run simply adds nothing to that statistic instead of a made-up number.
    Entry price, exit price and quantity are **null** on such a run and read as `—`: hundreds of matched
    orders have no single one, and inventing them would pollute every price-based view. Leverage,
    investment and the grid's own ROI are kept as informative detail and never fed into analytics.

  Neither form asks for a data source: both land on the profile's Journal CSV source (created on first
  use), and both suggest **symbols you have already traded** as you type. Any closed position — hand-entered,
  synced from an exchange, or imported from a Quantfury PDF or Journal CSV — is **editable afterwards**.
  Editing a synced or imported trade marks it as edited so subsequent syncs and re-imports preserve your changes
  without overwriting them. Every other statistic (PnL, win rate, streaks, calendar, trader style, pairs, fees) works unchanged.
- **Annotations & management**: a customizable per-user **tag taxonomy** (seeded with an *Origen* group you edit), free-text notes per position, and full position leg operations viewable. Supports **bulk tagging** (apply Origen tags to selected trades or all matching search filters), **tag archiving** (retire a tag from new assignments while every position that already carries it keeps it, and it stays available as a filter), and **soft-deletion** (single or bulk delete/hide trades).
- **Capital history & real ROI**: a dedicated **Capital** page tracks your trading capital as a
  dated history of **adjustments** (anchors: your real balance per exchange on a date) plus
  **automatic snapshots** carried forward from the latest anchor with the net PnL of trades closed
  since. An adjustment is a **hard cut** — PnL closed before it is considered settled into that
  balance — so deposits/withdrawals never read as trading gains. Snapshots are materialized by a background job
  (**daily / weekly / monthly**, set in Settings; `CAPITAL_SNAPSHOT_ENABLED` / `CAPITAL_SNAPSHOT_CRON`)
  and are editable to backfill history — **manual values always win**, editing a day turns it into
  an anchor, and individual snapshot days can be deleted or reset. Snapshot backfills can also be
  triggered on demand without waiting for the scheduled job. All day boundaries use the **user's time zone**.
  The first adjustment is the starting point: ROI and the capital chart stay empty until it exists.
- **Balances read from exchanges** (opt-in in Settings → Trading capital & risk): on each snapshot
  day and after every successful sync, the futures wallet balance (USDT/USDC, without unrealized PnL) of every connected exchange is
  read through its read-only API key and stored as that day's value — an anchor that re-bases the
  estimates, but not a hard cut on ROI. Sub-accounts of one exchange are summed; an exchange whose
  read fails is skipped and retried hourly; manual values always win. A **Fetch balances now** button
  reads them on demand. Supported: every API connector except Kraken spot (BitMart is closed).
  **Pionex** is the exception to "futures wallet only": its value is the whole wallet valued in USDT,
  bot account included, because that is where its bots keep the money — so it moves with the bots'
  unrealized result too.
  `CAPITAL_BALANCE_ENABLED` / `CAPITAL_BALANCE_CRON` control the job.
- **Trading capital & risk**: the dashboard block shows the **estimated current capital** (per
  exchange and total, derived from the capital history) and the **maximum to lose per trade** at two
  configurable **risk percentages**. It follows the Exchange filter but ignores Period/Origen.
- **ROI card, capital evolution & Monthly ROI**: the Statistics panel gains a **ROI** for the selected
  period — net PnL of the period's trades (counted from the most recent anchor) ÷ capital at the
  period's first day (that day's snapshot or adjustment); blank when no snapshot/adjustment exists at
  or before the period start. A **Monthly ROI** widget (placed last on the dashboard and in performance view)
  displays a yearly bar chart (`‹ year ›` navigation) plotting ROI per month using the same same-month capital basis rule,
  showing gaps for months without starting capital data. A **stacked area chart** plots the snapshotted capital per exchange
  with anchor days overlaid as markers — capital over time (including your adjustments),
  deliberately not the same thing as the Cumulative profit (PnL) chart. ROI widgets react to the Exchange filter
  (and ignore Origen and Period filters).
- **Read-only, encrypted credentials**: API keys are AES-GCM encrypted at rest and decrypted only in
  the sync worker — never returned to the browser. Use **read-only keys** (no trading, no withdrawal);
  the app warns on permission errors but cannot enforce this on the exchange.
- **CSV export**: **Export CSV** on the Positions page downloads every position matching the current
  filters — all pages, in the chosen sort order — in the [Journal CSV](#journal-csv-import) dialect
  (`;` separator, `.` decimals, UTC ISO timestamps), so exported trades re-import as-is. Extra columns
  after `note` (net PnL, currency, volume, leverage, investment, kind, source, tags) are export-only.
- **Backup & restore**: one-click **JSON export** of everything the authenticated user owns —
  including the capital history and risk settings, but never secrets — and a matching **import** that
  replaces the account's data, guarded by an explicit confirmation so a stray request can't wipe
  anything. Exports from older app versions import fine (the importer only refuses files newer than
  itself).
- **Account & sign-in**: sessions are stored server-side (Spring Session JDBC) and survive a restart;
  passwords are Argon2id and login is rate-limited per source IP. From *Settings* you can change your
  **password** and your **email address**, both gated on the current password. With SMTP configured
  the instance also offers **password reset by email** — a *Forgot your password?* link mails a
  single-use link valid for 60 minutes — and verifies an email change with a link to the new address.
  Completing either signs you out of every device. See
  [Password reset & email change by mail](#password-reset--email-change-by-mail-smtp).
- **UI & Analytics**: Spanish/English (persisted per user), light/dark/system theme, responsive on desktop and
  mobile. Every widget features a **Maximize** button (`⤢`) to open a high-resolution fullscreen modal overlay with auto-resizing charts and full detail view. An analytics dashboard with a shared **Period / Exchange / Origen** filter bar across 7 dedicated view tabs:
  - **Summary**: KPIs and equity curve chart.
  - **Performance**: Activity breakdown, daily PnL, and monthly summary.
  - **Behavior**: Win rate by hour of day (0–23) and weekday, long vs. short direction performance, and trader style breakdown (scalper/day/swing with duration metrics).
  - **Streaks**: Winning & losing streak stats (average & longest length/PnL), recovery rate after losses, and a monthly PnL calendar.
  - **Pairs**: Rankings for most traded, most profitable, and least profitable pairs.
  - **Fees**: Daily fee breakdowns, cumulative fees chart, and return-on-fees efficiency ratio.
  - **Capital**: Trading capital risk calculator, capital evolution stacked area chart, and Monthly ROI.
  Settings clearly shows the active **time zone**, which governs day boundaries and ROI periods everywhere.

## How it works

Each connector maps its own naming and payloads to a single canonical `PositionRecord`
(`BASE/QUOTE` symbol, side, open/close times, quantity, entry/exit price, and separate
PnL/fees/funding). The sync engine upserts those records idempotently and advances a per-source
cursor.

- **Bitunix** returns already-aggregated closed positions, so realized PnL, fees and funding come
  straight from the exchange.
- **BingX** exposes only raw fills, which a shared reconstructor folds into flat-to-flat positions.
  Because BingX's fill endpoint reports **no per-fill PnL**, realized PnL is computed from the leg
  prices (gross of fees, which are tracked separately), and quantity is derived from notional ÷ price.
  The walk is anchored on the open positions BingX reports at sync time, so a history that starts
  inside a position (its opening fills aged out of the API) is not read as starting flat; the
  unrebuildable position is dropped with a warning and everything after it is reconstructed normally.
- **BitMart** also exposes only fills, folded by the same reconstructor — but its fills carry
  `realised_profit` and `paid_fees`, so PnL/fees come straight from the payload. Fill volume is in
  contracts; the displayed quantity is scaled by the contract size from BitMart's public details
  endpoint.
- **Binance** has no closed-position endpoint, and its fill endpoint *requires* a symbol — so the
  income endpoint (which takes none) is read first to learn which symbols actually traded in the
  window, and only those are fetched. The same response carries the funding rows, which are folded in
  as money-only fills, so Binance funding is real rather than zero.
- **Bybit** could use its closed-PnL endpoint, but that returns one row per closing *order* rather than
  per position, and rows cannot be recombined reliably once a position is scaled into between two
  partial closes. Fills give the correct flat-to-flat lifecycle instead, and funding arrives in the
  same execution stream.
- **OKX, Bitget, Gate.io, MEXC, KuCoin Futures and Toobit** all serve finished positions. Each reports the money
  its own way — some give gross PnL with negative fee components, some give the net figure and leave the
  gross to be backed out — so every connector's mapping is asserted by deriving net back to the
  exchange's own published net for a sample payload. Gate.io needs the least work of any source: its
  payload already splits PnL into trading result, funding and fees, exactly as tradelog stores them.
- **Toobit** reports each closed position in contracts, so the quantity is scaled by the contract
  multiplier from its public exchange info, and its `realizedPnL` is already net of the opening and
  closing fees, so the gross is backed out. Its history endpoint itemises no funding, so none is recorded.
- **Pionex** is read through its Bot API (`/api/v1/bot/orders?status=finished`), not its trade history:
  hand-placed futures come from its futures API instead (next point).
  Cross-margin futures grids report their profit, fees and funding directly. An **isolated futures
  grid** reports no profit figure, so its result is derived as the amount returned at close plus profit
  withdrawn, minus investment and extra margin. A **spot grid** has its `realizedProfit` zeroed once
  closed, so its result is derived as the quote returned plus leftover base at the close price, plus
  profit withdrawn, minus total investment; the closing fee is recorded as a fee. Pionex reports no
  spot volume, so it is estimated as rounds × 2 × order size × the grid's average level price, plus
  the opening buy and closing sale, and the note says the volume is estimated. Neutral grids are stored as LONG with
  a note saying so; copy-trading bots and bots that failed before trading are skipped.
- **Pionex hand-placed futures** come from Pionex's futures API (`/uapi/v1`), which its docs label
  internal. Closed positions (`account/historyPositions`) carry cumulative long cost and short proceeds
  but no PnL or fees, so realized PnL is proceeds minus cost (a liquidation reported beside the closing
  leg is added to it), fees are the fills (`trade/fills`, read per symbol) inside the position's
  lifetime, and funding is `trade/fundingFee` over the same span. When two hedge-mode positions overlap
  on one symbol, a fill goes to the side its order names and a funding payment to the side its sign
  implies; fees or funding in another coin are left out and the note says so. Bots and manual futures
  keep separate sync watermarks in the one source's cursor, so a recent bot never hides older manual
  trades. Never yet checked against a live account: compare a few trades with Pionex's history.
- **Kraken Futures** is its own platform with its own signing scheme. Only linear perpetuals (`PF_`) are
  imported, and no fee is recorded at all — Kraken documents that the fee values these endpoints return
  no longer reflect what was charged, and `realized_pnl` is null on any paged request, so PnL comes from
  the leg prices instead.
- **Quantfury** PnL is likewise computed from the leg prices (its prices already include the spread
  and it charges no commission, so fees and funding are zero) and validated to match Quantfury's own
  printed totals.

## Tech stack

- **Backend**: Kotlin 2.4 · Spring Boot 4.1 (web, security, data-jpa, session-jdbc, actuator) ·
  Java 25 · PostgreSQL + Flyway · Argon2 · Bucket4j · Apache PDFBox · Micrometer/Prometheus.
- **Frontend**: React 19 · Vite 8 · TypeScript 7 · Tailwind 4 · TanStack Query · react-router 7 ·
  i18next · Recharts.
- **Infra**: Docker Compose; an externally-managed Postgres on a shared Docker network; the frontend
  is served by nginx (SPA + `/api` proxy) behind an external reverse proxy.

## Running it

Prerequisites: Docker, and a PostgreSQL reachable on the shared Docker network (default
`all_dockers`) with a database + user already created for tradelog. The migrations run
`CREATE EXTENSION IF NOT EXISTS pgcrypto`, so the tradelog role needs permission to create
extensions (or pre-create the extension as a superuser).

```bash
cp .env.example .env
```

Edit `.env`:

- set `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD`,
- keep `REGISTRATION_MODE=open` so the first user can self-register,
- generate an encryption key for stored API credentials:
  `openssl rand -base64 32` → `TRADELOG_CRYPTO_KEY` (keep it **stable** — rotating it makes
  previously stored credentials undecryptable),
- optionally set `APP_PUBLIC_URL` and the `SMTP_*` / `MAIL_FROM` group to enable password reset by
  email and verified email changes (see below),
- for local plain-HTTP testing set `APP_COOKIE_SECURE=false`.

CI publishes both images to GitHub Container Registry on every green push to `main`, as
`ghcr.io/sephiman/tradelog-backend` and `ghcr.io/sephiman/tradelog-frontend` (tags `latest` and
`sha-<commit>`); `docker-compose.yml` points at these `:latest` tags and keeps its `build:` blocks.

**Deploy host — pull the published images.** GHCR packages are private by default, so log in once
with a personal access token that has the `read:packages` scope:

```bash
docker login ghcr.io -u <github-user>      # paste the token as the password
docker compose pull --policy always && docker compose up -d
```

Always pull before `up`: without it, `up -d` keeps reusing whatever `latest` is already on the host.
`--policy always` makes a failed pull (e.g. not logged in) an error; otherwise Compose only warns and
silently builds from source because the services also have a `build:` block.

**Local — build from source.**

```bash
docker compose up -d --build
```

A local build is tagged with the same `ghcr.io/...:latest` name as the published image, so the two
overwrite each other; run `docker compose pull` to get back to the CI image.

- Frontend: <http://localhost:8088> (override with `FRONTEND_PORT`)
- Backend API is proxied under `/api`; management endpoints (health/Prometheus) are on port `9090`.

Register the first account, create a profile, then add data sources. To seed an admin on first run
instead of self-registering, set `ADMIN_EMAIL` / `ADMIN_PASSWORD` and use a non-`open` registration
mode.

### Password reset & email change by mail (SMTP)

Optional, and configured as a **group**: `SMTP_HOST`, `SMTP_PORT` (default `587`), `SMTP_USERNAME`,
`SMTP_PASSWORD`, `SMTP_STARTTLS` (default `true`), `MAIL_FROM`, plus `APP_PUBLIC_URL`. With none of
them set nothing changes: no *Forgot your password?* link, the reset endpoints answer 404, and an
email change applies without verification. A **partial** group counts as not configured — the
features stay hidden and the backend logs one `smtp_partially_configured` warning at startup naming
the missing variables, so there is never a link whose mail cannot go out.

- **Password reset**: *Forgot your password?* → a form asking only for the email → the page always
  says the same thing ("if an account exists for that address, an email is on its way"), whether or
  not the address is known. The lookup, the token and the SMTP round-trip all happen off the request
  thread, so the answer is identical in body and timing either way (no user enumeration). The mail is
  localized (EN/ES, per the stored preference) and carries a link to
  `<APP_PUBLIC_URL>/reset-password?token=…` on a line of its own, built from `APP_PUBLIC_URL` and
  never from request headers, so a forged `Origin`/`Host` cannot poison it.
- **Email change** (*Settings → Email address*): always requires the current password, so a stolen
  session cookie is not enough to move the account's recovery channel. With SMTP configured nothing
  changes until the link mailed to the **new** address is opened, and the **old** address gets a
  notice (no link, and it does not name the new address) so its owner can react — changing the
  password, by either route, cancels a change still in flight. Without SMTP there is no channel to
  verify with and no reset flow to protect, so the password check alone carries it and the address
  changes at once, with the caller's session rebuilt under the new address.
- **Tokens**: 256 random bits, sent once, only the SHA-256 hash stored, **valid 60 minutes**,
  **single-use**, and asking again invalidates any previous unused link. Unknown, expired and used
  all return one code — never which of the three it was.
- **Completion** deletes every `SPRING_SESSION` row of the user, so a session opened by whoever
  prompted the change does not survive it.
- **Rate limits** (Bucket4j, in-memory, consumed before any lookup so a 429 reveals nothing): 3 reset
  requests per target email per hour, 10 per source IP per hour, and 3 email-change requests per
  account per hour. Tunable under `app.password-reset.*` / `app.email-change.*` in `application.yml`.
- **Delivery** is fire-and-log: one structured line per attempt (`password_reset_mail`,
  `email_change_mail`) with the outcome, the SMTP response on failure, the user id and a token *hash
  prefix* — never the token — and no retry queue. A failed send never fails the request. Counters:
  `tl_password_resets_total{outcome}` and `tl_email_changes_total{outcome}`.
- **Gmail as the relay**: Google rejects regular account passwords over SMTP. The account needs
  **2-Step Verification** and an **App Password** (the 16-character value is `SMTP_PASSWORD`), with
  `SMTP_HOST=smtp.gmail.com`, `SMTP_PORT=587`, `SMTP_STARTTLS=true`, `SMTP_USERNAME=<the Gmail
  address>` and `MAIL_FROM` set to that same address (or a verified *Send mail as* alias).
- **Out of scope**: email verification on registration, an admin "reset another user" action, and any
  other outbound mail.

### AI trading-style analysis

Optional, and configured as a **group**: `AI_API_KEY`, `AI_BASE_URL` (default
`https://opencode.ai/zen/go/v1`), `AI_MODEL` (default `deepseek-v4.1-flash`), `AI_TIMEOUT_MS`
(default `120000`). Any OpenAI-compatible chat-completions API works by changing env only. Without
`AI_API_KEY` the feature does not exist: `/api/features` reports `ai=false`, every AI endpoint answers
404, and the dashboard renders nothing for it. A **partial** group counts as not configured and logs
one `ai_partially_configured` warning at startup naming the missing variables.

Even with a provider configured, each user turns the feature on themselves (*Settings → AI analysis*).
The analysis lives in a **"AI analysis" tab on the dashboard**: it sends the aggregates the dashboard
is already showing for the current Period / Exchange / Origen filters — each figure with its sample
size, breakdown buckets under 10 trades dropped and counted — to the provider, and the answer is a
list of observations with the exact payload fields each claim rests on, a confidence level, and a
separate section for what cannot be concluded because the sample is too small. Every cited value is
verified against the payload automatically (unverified citations are struck through in the UI and
counted on the run; matching citations link straight to the filtered **Positions** view), and runs
plus persisted **follow-up Q&A** stay expandable and comparable per profile.

Privacy, enforced end to end: **only aggregate numbers and anonymized closed trade rows travel** — never API keys or credentials,
wallet addresses, email or user ids, profile names, data-source labels, external or internal trade ids, or position
notes. Tag and group names are anonymized **in the browser** (Tag A, Tag B…) before
anything leaves it, and only this app maps them back when rendering. The user's own prompt language
(EN/ES) is the answer's language. Runs are rate-limited (10 per user per hour) because each one costs
provider tokens, and the run rows log token counts and latency for the operator. No analysis is
triggered automatically: only the user's button press sends anything.

## Connecting your accounts

Open **Settings → Data sources** for the active profile and add a source.

### How far back each source goes

History coverage differs **per source** — it's a limit of each platform, not of tradelog:

| Source | History available | How |
| --- | --- | --- |
| **Bitunix** | Full — since you opened the account | Signed REST; closed positions, backfilled on first sync |
| **Bybit** | ~2 years | Closed positions are per closing *order*, so fills are used instead and folded flat-to-flat; funding included |
| **OKX** | **Last 90 days** | Closed positions with PnL, fees and funding all reported separately |
| **Bitget** | **Last 90 days** (30 per request) | Closed positions, Unified Trading Account API (v3) |
| **Bitget Classic** | **Last 90 days** (30 per request) | The same, on the pre-UTA classic API (v2), for accounts not upgraded. A UTA key is rejected here and vice versa |
| **Binance** | **~3 months** | No closed-position API at all: fills are reconstructed, and since fills require a symbol, the income endpoint reveals which symbols traded — that endpoint's 3-month retention is the real limit, not the 6 months of fills. Funding included |
| **Gate.io** | As far as Gate retains | Closed positions, already flat-to-flat, with PnL pre-split into trading result / funding / fees |
| **MEXC** | As far as MEXC retains | Closed positions with PnL and fees. **MEXC restricts futures API access**, so a new key may simply be refused |
| **KuCoin Futures** | **Last 3 months** (7 per request) | Closed positions. Quantity is *derived* from the PnL and prices — this endpoint reports no size |
| **Pionex** | Every finished bot Pionex lists | Closed trading bots only (futures grid, cross-margin futures grid, spot grid), one grid run each, plus hand-placed USDT-M perpetuals with derived PnL (proceeds − cost; fees from fills, funding from funding history). Isolated futures and spot grid PnL is derived (returned + withdrawn − invested) — check one against Pionex's screen |
| **Toobit** | As far as Toobit retains | Closed positions, sized in contracts and scaled by the contract multiplier. PnL and fees from Toobit; funding is not itemised. Every API key **expires 90 days** after creation |
| **Kraken Futures** | As far as Kraken retains | Its own platform and auth. Linear perpetuals (`PF_`) only. **Fees are not imported** — Kraken states its API fee values no longer reflect what was charged |
| **Kraken** (spot) | Effectively all of it | A different account and balance from Kraken Futures. Positions are rebuilt from trade history, so a holding never fully sold does not appear until it is closed. Real fees; no funding; PnL in the pair's quote currency (often USD/EUR, never converted) |
| **BingX** | **Only ~the last 30 days** | The `allFillOrders` API serves no older fills and at most 512 per request (oldest first), so each window is re-requested from its last fill until nothing new arrives. A position **opened before** that 30-day range cannot be rebuilt when it closes. The walk is anchored on the open positions BingX reports right now, so such a position is recognised and dropped with a warning instead of being mistaken for a new one that swallows every later trade on the symbol |
| **BitMart** | As far as its fill API retains — **the exchange closes on 2026-08-26** | Keyed REST; fills pulled in 7-day windows until the history runs dry |
| **Coinbase** | Varies by account region / gateway | Two connectors: the global Deribit gateway and the EU/CFM v3 REST. Both reconstruct from fills; USDC/USD-margined products only. EU SCA two-factor challenges may block unattended reads |
| **Hyperliquid** | The last **10,000 fills** | Queried by wallet address alone; no key or signature. USDC-margined perpetuals only |
| **Aster** | As far as Aster retains | Reconstructs from fills; supports V1 HMAC or V3 Pro API Agent keys. USDT/USDC-margined perpetuals only |
| **Lighter** | Up to **12 months / 1M trades** | Read-only token. USDC-margined perpetuals only |
| **GRVT** | As far as GRVT retains | Consolidated position-history endpoint; USDT/USDC-margined perpetuals only. Leverage stored when reported |
| **Quantfury** | Full — whatever is in the exported PDF (typically your entire history) | Manual PDF import |
| **Journal CSV** | Whatever you import | Manual CSV in the canonical format — for hand-kept journals or exchanges that no longer exist |

**BitMart is shutting down on 2026-08-26.** Sync it one last time and withdraw your funds before
then; once the API is gone, any trade left there can no longer be imported. tradelog handles the
closure as a **freeze, never a deletion**: on that date the data source moves itself to `DISABLED` so
the nightly sweep stops calling a dead host, and everything already imported stays put — positions,
PnL, fees, capital snapshots and adjustments all keep counting in every analytic for the period they
cover. Record the withdrawal the ordinary way, as a capital **adjustment to 0** (an anchor, so it
reads as money leaving rather than as a trading loss); the BitMart column then simply carries 0
onward. A venue sitting at 0 with nothing left feeding it drops out of the dashboard's *Trading
capital & risk* block, but stays in the Exchange filter, on the Capital page and in every historical
view.

So for **BingX**, sync it regularly — anything older than ~30 days is gone for good once it ages out of the API. For full long-term history on a platform that doesn't expose it via API, a Quantfury-style PDF/export import is the only path. For **dead exchanges** with no export at all, convert whatever records you kept into the **Journal CSV** format (see [Journal CSV import](#journal-csv-import)) — the in-app format reference is written so any AI assistant can do the conversion for you.

### Exchanges (API)

The same three steps for every exchange — Binance, Bybit, OKX, Bitget, Bitget Classic, Bitunix,
BingX, BitMart, Kraken Futures, Kraken spot, Gate.io, MEXC, KuCoin Futures, Toobit, Pionex, Coinbase,
Hyperliquid, Aster, Lighter and GRVT:

1. On the exchange, create an API key with **read-only** permissions — **no trading and no
   withdrawal** scope. (tradelog never needs more; a key with write scope is flagged.)
2. In tradelog, add a data source of that kind, give it a label (e.g. the sub-account or strategy
   name), and paste the **API key** and **API secret**. Three exchanges need a third field:
   **OKX**, **Bitget** (both generations) and **KuCoin Futures** also ask for the **API passphrase** you chose when
   creating the key — the form shows that input only for them. **Hyperliquid** asks only for a
   **wallet address**, **Lighter** only for a **read-only token**, **GRVT** accepts an optional
   **sub-account ID**, and **Aster** accepts an optional **V3 Agent signer address**. It is encrypted
   at rest like the secret and never shown again.
3. The source syncs automatically on your next login, or immediately via **Sync now**. The first sync
   backfills as much history as that exchange's API allows, which varies a great deal — see
   [How far back each source goes](#how-far-back-each-source-goes). If the credentials are rejected or
   lack read permission, the source moves to an **Error** state with an actionable message.

Step 1 is the fiddly one, and every exchange words it differently, so the form carries the answer:
the **How do I get these credentials?** link under it expands into that exchange's own click-path —
where its API page is, what to name the key, the exact permission labels to tick (and to leave
alone), whether a passphrase is involved, what to do about IP restriction on a self-hosted setup, and
the reminder that the secret is shown only once. It follows the **Source** dropdown, and the same link
sits inside **Replace credentials** for when a key is rotated. For Quantfury it explains the PDF export
instead, since there is no key to create.

Per-exchange notes worth knowing before you connect:

- **Bitget** comes in two flavours because the keys are not interchangeable: pick **Bitget** if your
  account is on the **Unified Trading Account**, and **Bitget Classic** if it is not. The wrong one is
  refused by Bitget itself. They are kept as separate venues, so if you upgrade to UTA later you will
  have two capital columns; anchor the old one to 0 on the switchover date to wind it down.
- **Kraken Futures** is a separate platform from Kraken spot, with its own API key page. Only linear
  perpetuals (`PF_`) are imported, and **fees are not** — Kraken documents that the fee values its API
  returns no longer reflect the fees actually charged, so importing none beats importing a wrong one.
- **Kraken spot** is the other Kraken, and a different account and balance — it appears as the venue
  "Kraken". Because spot has no closed-position concept, positions are rebuilt from your trade history:
  a buy that you later sell in full becomes one LONG position, and anything you still hold is an open
  position that correctly does not appear. There is no funding and no shorting, its fees *are* real, and
  its PnL is recorded in the pair's quote currency — Kraken quotes plenty of pairs in USD and EUR, and
  nothing in tradelog converts between currencies. The first sync walks back a decade in 30-day windows
  and paces itself against Kraken's decaying call counter, so expect it to take a while.
- **MEXC** restricts futures API access, so a newly created key may be refused outright. A permissions
  error there is that restriction rather than a misconfiguration.
- **KuCoin Futures** reports no position size on its closed-position endpoint, so quantity is derived
  from the PnL and the entry/exit prices — exact for a linear perpetual, except on a trade that opened
  and closed at the same price, which keeps a zero quantity. Its PnL, fees and funding are exact.
- **Toobit** keys expire **90 days** after creation regardless of their settings, so a source that starts
  failing with a credentials error needs a fresh key via **Replace credentials**. Its history endpoint
  reports PnL net of fees and carries no funding line, so funding is not itemised for Toobit.
- **Pionex** needs only **Enable reading** on the key. Only finished bots are imported; a bot appears
  after the first sync following its close.
- **BitMart**'s private reads are keyed, not signed, so only the API key is actually used — and it
  **closes on 2026-08-26** (see above).
- **Coinbase** is split into two source kinds because retail futures access varies by region and API
  gateway: use **Coinbase Futures** for the global Deribit-powered gateway, or **Coinbase EU Futures**
  for the Advanced Trade v3 REST surface used in the EU/CFM. Both map to the "Coinbase" venue so their
  capital and ROI are not split. EU accounts may require an SCA **proof_token** for unattended reads.
- **Hyperliquid** is address-only: paste the wallet address you trade perpetuals with. No API key or
  signature is needed, and only USDC-margined perpetuals are imported.
- **Aster** supports two key generations: legacy **V1 HMAC** (API key + secret) and **V3 Pro API**
  Agent keys (main wallet address + agent private key + agent signer address). Pick the one your key
  is. Only USDT/USDC-margined perpetuals are imported.
- **Lighter** connects with a **read-only token** (`ro:…`) created in Lighter's settings. It exposes
  fills and funding but cannot trade or withdraw. Only USDC-margined perpetuals are imported.
- **GRVT** uses a read-only API key. Trading Account keys return their sub-account ID automatically;
  Funding Account keys need the sub-account ID pasted into the optional field. Only USDT/USDC-margined
  perpetuals are imported; leverage is stored when GRVT reports it.

### Quantfury (PDF import)

Quantfury has no public API, so you import its official **Trading History Report** PDF. To download it:

1. Open Quantfury and go to **Trading History** — in the **side menu** of the mobile app, or the
   **main menu** of the [web platform](https://trading.quantfury.com/trading_history).
2. Open the **Closed Positions** tab.
3. *(Optional)* Tap the **filter icon** (top right) to filter by asset type or change the sort order.
   Importing is idempotent, so the filter you choose doesn't matter — you can export everything.
4. At the **bottom of the page**, tap the **PDF** icon to download the report.

Then in tradelog:

1. Add (or open) a data source of kind **Quantfury**.
2. Use its upload card: choose the downloaded PDF and press **Preview** to see how many closed
   positions were found, the date range, and the total realized PnL.
3. Press **Import** to save them.

Re-uploading a newer export is safe — positions are de-duplicated by a deterministic key, so existing
ones are skipped and only new closes are added. Quantfury's realized PnL is recomputed from the leg
prices (no separate fees/funding), and tradelog cross-checks the aggregate against Quantfury's own
printed totals.

> Steps follow Quantfury's [Trading History help article](https://help.quantfury.com/en/articles/5448773-trading-history)
> and may change with app versions.

### Journal CSV import

For trades that live nowhere else — a hand-kept spreadsheet, an exchange that has since shut down — you
import a CSV in tradelog's **canonical closed-position format**. Each row is one flat-to-flat closed
position, so no reconstruction is needed.

1. Add (or open) a data source of kind **Journal CSV**.
2. Expand **Show CSV format reference** on its upload card. It documents the dialect (UTF-8, `;`
   separator, `,`/`.` decimals, ISO dates), every column, and a worked example.
3. The reference includes an **AI hint**: paste the whole reference into any AI assistant together with
   your old records (a screenshot, a PDF statement, a messy spreadsheet) and ask it to emit a CSV in
   exactly that format. tradelog never parses your original mess — only the clean canonical CSV.
4. **Preview** validates the file and surfaces non-fatal warnings (rows whose close date precedes the
   open date; rows that look like positions already imported from another source — which would
   double-count PnL). Then **Import**.

A single trade is faster to type than to convert: **Positions → Add by hand** writes the same row through
a form. It asks for no data source — it reuses the profile's Journal CSV source, creating one labelled
*Manual* if there is none, because what decides the venue (and so the capital and ROI grouping) is the
trade's own **Exchange** field, not which source holds the row. Leave *Realized PnL* blank and it is
derived from the leg prices, exactly as the CSV does. Any closed position stays editable afterwards,
and editing a synced trade protects it against being overwritten by the next sync.

A **closed grid bot** has its own tab in that dialog rather than being encoded as a trade: it reports the
PnL figure the venue showed and leaves entry price, exit price and quantity empty, because a run of
hundreds of matched orders has no single one. Pionex bots arrive this way automatically. Put the venue on its own (e.g. `BingX Strategy`, since that
account holds separate money) and tag it *Grid bot* to keep it filterable. The Journal CSV has no columns
for a grid run — use the form.

The canonical header is:

```
symbol;side;opened_at;closed_at;quantity;entry_price;exit_price;realized_pnl;fees;funding;exchange;note
```

Only `symbol`, `side`, `opened_at`, `closed_at`, `entry_price` and `exit_price` are required. Realized
PnL is the supplied `realized_pnl` (gross, before fees) when present, otherwise computed from the leg
prices `(exit − entry) × qty`, negated for shorts — the same convention the other connectors use. If
you only have position totals and no per-unit price, set `quantity=1` and put the total invested /
returned in `entry_price` / `exit_price`. The optional `exchange` column records the venue the trade
happened on (e.g. `FTX`); when blank, the data source's label is used — so naming the source after the
venue and omitting the column works for a single-venue file. Every position carries this **exchange**
(for the live connectors it's simply the venue's own name), and the Positions page lets you
filter by it. Re-importing the same file is idempotent (positions are keyed by a deterministic hash); each
Journal CSV source has its own id namespace, so its rows can never collide with positions synced from
an exchange.

## Development

The backend builds with the standard Gradle wrapper (a JDK 25 locally), or via the Gradle Docker
image with no local toolchain:

```bash
cd backend && ./gradlew build          # compile + test + bootJar (local JDK)
docker build ./backend                 # compile + bootJar (no local toolchain)
```

**Tests.** Unit tests need nothing extra; the **integration tests use Testcontainers**, so the test
JVM needs access to a Docker daemon. Run with the host Docker socket mounted (and a host override so
Testcontainers' mapped ports are reachable from inside the build container):

```bash
docker run --rm \
  -v "$PWD/backend:/workspace" \
  -v /var/run/docker.sock:/var/run/docker.sock \
  --add-host host.docker.internal:host-gateway \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  -e TESTCONTAINERS_RYUK_DISABLED=true \
  -w /workspace gradle:9.8.2-jdk25 gradle --no-daemon test
```

On a host with a local Gradle + Docker, plain `gradle test` works directly. Integration tests
(`*IntegrationTest`, `*LifecycleTest`, `ApplicationContextTest`, …) spin up a real PostgreSQL via
Testcontainers and exercise the full Spring context, Flyway schema, JDBC sessions, the
profile-ownership interceptor, credential encryption, idempotent position upsert, the taxonomy, the
capital-history engine (anchors, carry-forward, snapshot cadence, ROI), the Quantfury PDF import,
and the mail-backed identity flows (password reset and email change, against a recording mail sender).

Frontend (Node 26):

```bash
cd frontend
npm install
npm run dev      # http://localhost:5173, proxies /api -> http://localhost:8080
npm run build
npm run test
```

To validate the Quantfury parser against a real export, point an opt-in test at the file:

```bash
TRADELOG_REAL_PDF=/path/to/report.pdf \
  gradle --no-daemon test --tests "*RealPdfSmokeTest*"
```

(The test skips when the variable isn't set, so no personal data is committed.)

## Status & caveats

- **Bitunix** and **BingX** have been verified against real accounts: synced quantities, realized PnL,
  fees and funding match each exchange's own UI. Note the **history limits** above — **BingX only
  serves ~the last 30 days** of fills via its API, so older BingX trades cannot be backfilled. BingX
  realized PnL is computed from leg prices (gross; fees tracked separately) since its fill endpoint
  reports none; Bitunix reports its own PnL/fees/funding directly.
- The **BitMart** connector follows the same fill-reconstruction path as BingX (PnL/fees taken from
  the fill payload, mapping verified against BitMart's official SDK); history depth depends on how
  far back its fill API still serves data. BitMart **closes on 2026-08-26** — see above.
- The **seventeen newer sources** (Binance, Bybit, OKX, Bitget, Bitget Classic, Kraken Futures, Kraken spot,
  Gate.io, MEXC, KuCoin Futures, Toobit, Pionex, Coinbase, Hyperliquid, Aster, Lighter, GRVT) were built against
  each venue's current official API documentation, with the endpoint, pagination model, symbol format
  and money semantics verified per exchange before any code was written. Their field mappings are
  unit-tested against representative payloads — each one asserting that net PnL derives back to the
  figure that exchange itself publishes — but they have **not yet been reconciled against live accounts**
  the way Bitunix and BingX have. Check the first sync's totals against the exchange's own UI before
  trusting them, and note the per-exchange caveats already listed: MEXC may refuse a new key outright,
  Kraken Futures imports no fees, KuCoin Futures derives quantity from PnL and prices, and Coinbase EU
  accounts may be blocked by SCA proof_token requirements.
- The **Quantfury** parser is validated end-to-end against a real report (computed vs printed PnL agree
  to rounding). Re-uploading the same export is safe.
- **API keys must be read-only.** The app detects and warns on permission errors but cannot enforce
  key scope on the exchange — that's on you when creating the key.
- Out of scope (Phase 1): open/unrealized positions, currency conversion, and profiles shared between users. (Fine-grained analytics like win rate, expectancy, average R:R, hourly/weekday distribution, trader style, streaks, and fee efficiency are fully built and live in the dashboard.)
