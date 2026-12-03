// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.capital

import com.sephilabs.tradelog.IntegrationTestBase
import com.sephilabs.tradelog.datasource.CreateDataSourceRequest
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.identity.user.User
import com.sephilabs.tradelog.identity.user.UserRepository
import com.sephilabs.tradelog.profile.Profile
import com.sephilabs.tradelog.profile.ProfileKind
import com.sephilabs.tradelog.profile.ProfileRepository
import com.sephilabs.tradelog.sync.SyncService
import com.sephilabs.tradelog.sync.SyncTrigger
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId

/** Balance reads end to end: real connectors and database, stand-in Binance and Bybit venues. */
class ExchangeBalanceIntegrationTest @Autowired constructor(
    private val balances: ExchangeBalanceService,
    private val capital: CapitalService,
    private val history: CapitalHistoryService,
    private val users: UserRepository,
    private val profiles: ProfileRepository,
    private val dataSourceService: DataSourceService,
    private val dataSources: DataSourceRepository,
    private val syncService: SyncService,
) : IntegrationTestBase() {

    companion object {
        private val venue: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/fapi/v3/balance") { exchange ->
                val body = """[{"accountAlias":"x","asset":"USDT","balance":"600.00","crossUnPnl":"25.0"}]""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            // Every other Binance path (trade history) answers "no rows", so a sync succeeds empty.
            createContext("/") { exchange ->
                val body = "[]".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            // Bybit answers with an invalid-key error: its read fails.
            createContext("/v5/account/wallet-balance") { exchange ->
                val body = """{"retCode":10003,"retMsg":"API key is invalid.","result":{}}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

        @Suppress("unused") // called by Spring through @DynamicPropertySource
        @JvmStatic
        @DynamicPropertySource
        fun venues(registry: DynamicPropertyRegistry) {
            val url = "http://127.0.0.1:${venue.address.port}"
            registry.add("app.connectors.binance.base-url") { url }
            registry.add("app.connectors.bybit.base-url") { url }
        }
    }

    private fun newProfile(): Profile {
        val user = users.save(User(email = "bal${System.nanoTime()}@example.com", passwordHash = "x", timeZone = "Europe/Madrid"))
        return profiles.save(Profile(userId = user.id, kind = ProfileKind.PERSONAL, name = "Main"))
    }

    private fun connect(profile: Profile, kind: SourceKind, label: String): DataSource {
        val dto = dataSourceService.create(profile.id, CreateDataSourceRequest(kind, label, "key", "secret"))
        return dataSources.findById(dto.id).orElseThrow()
    }

    private fun optIn(profile: Profile, enabled: Boolean = true) {
        capital.updateSettings(
            profile.id,
            UpdateCapitalSettingsRequest(RiskPercentsInput(BigDecimal.ONE, BigDecimal("2")), fetchExchangeBalances = enabled),
        )
    }

    private fun today() = LocalDate.now(ZoneId.of("Europe/Madrid"))

    private fun storedToday(profile: Profile): List<SnapshotValueDto> =
        history.snapshotSeries(profile.id, today(), today()).days.singleOrNull()?.values.orEmpty()

    @Test
    fun `sums every sub-account of a venue into one exchange value for today`() {
        val profile = newProfile()
        connect(profile, SourceKind.BINANCE_FUTURES, "main")
        connect(profile, SourceKind.BINANCE_FUTURES, "sub")

        val result = balances.fetchAll(profile.id)

        assertThat(result.recorded).containsExactly("Binance")
        val value = storedToday(profile).single()
        assertThat(value.source).isEqualTo(SnapshotSource.EXCHANGE)
        assertThat(value.amount).isEqualByComparingTo("1200")
    }

    @Test
    fun `a venue whose read fails is reported and nothing is stored for it`() {
        val profile = newProfile()
        connect(profile, SourceKind.BINANCE_FUTURES, "main")
        connect(profile, SourceKind.BYBIT, "main")

        val result = balances.fetchAll(profile.id)

        assertThat(result.recorded).containsExactly("Binance")
        assertThat(result.failed).containsExactly("Bybit")
        assertThat(storedToday(profile).map { it.exchange }).containsExactly("Binance")
    }

    @Test
    fun `file-import venues are never offered for balance reads`() {
        val profile = newProfile()
        connect(profile, SourceKind.BINANCE_FUTURES, "main")
        dataSourceService.create(profile.id, CreateDataSourceRequest(SourceKind.JOURNAL_CSV, "journal"))

        assertThat(capital.overview(profile.id).balanceExchanges).containsExactly("Binance")
    }

    @Test
    fun `the scheduled read only runs for profiles that opted in`() {
        val profile = newProfile()
        connect(profile, SourceKind.BINANCE_FUTURES, "main")

        assertThat(balances.fetchDue(profile.id).recorded).isEmpty()
        optIn(profile)
        assertThat(balances.fetchDue(profile.id).recorded).containsExactly("Binance")
    }

    @Test
    fun `a successful sync reads the venue balance only when the profile opted in`() {
        val profile = newProfile()
        val source = connect(profile, SourceKind.BINANCE_FUTURES, "main")

        syncService.syncApiSource(source, SyncTrigger.MANUAL)
        assertThat(storedToday(profile)).isEmpty()

        optIn(profile)
        syncService.syncApiSource(source, SyncTrigger.MANUAL)
        val value = storedToday(profile).single()
        assertThat(value.source).isEqualTo(SnapshotSource.EXCHANGE)
        assertThat(value.amount).isEqualByComparingTo("600")
    }

    @Test
    fun `the scheduled read skips a venue that already has a manual value today`() {
        val profile = newProfile()
        connect(profile, SourceKind.BINANCE_FUTURES, "main")
        optIn(profile)
        history.saveAdjustments(
            profile.id,
            SaveAdjustmentsRequest(today(), listOf(AdjustmentEntryInput("Binance", BigDecimal("999")))),
        )

        assertThat(balances.fetchDue(profile.id).recorded).isEmpty()
        assertThat(storedToday(profile).single().source).isEqualTo(SnapshotSource.MANUAL)
    }
}
