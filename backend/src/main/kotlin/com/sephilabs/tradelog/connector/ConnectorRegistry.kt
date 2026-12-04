// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector

import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.datasource.SourceKind
import org.springframework.stereotype.Component

/** Indexes the available [Connector] beans by [SourceKind] (factory lookup). */
@Component
class ConnectorRegistry(connectors: List<Connector>) {

    private val byKind: Map<SourceKind, Connector> = connectors.associateBy { it.kind }

    fun get(kind: SourceKind): Connector =
        byKind[kind] ?: throw AppException.badRequest("CONNECTOR_NOT_AVAILABLE", kind.name)

    fun api(kind: SourceKind): ApiConnector =
        get(kind) as? ApiConnector ?: throw AppException.badRequest("CONNECTOR_NOT_API", kind.name)

    /** The balance reader for [kind], or null when that venue cannot report a balance. */
    fun balance(kind: SourceKind): BalanceConnector? = byKind[kind] as? BalanceConnector

    /** The running-bot reader for [kind], or null when that venue runs no bots tradelog can read. */
    fun runningBots(kind: SourceKind): RunningBotConnector? = byKind[kind] as? RunningBotConnector

    /** The open-position reader for [kind], or null when that venue cannot report them. */
    fun openPositions(kind: SourceKind): OpenPositionConnector? = byKind[kind] as? OpenPositionConnector

    fun file(kind: SourceKind): FileImportConnector =
        get(kind) as? FileImportConnector ?: throw AppException.badRequest("CONNECTOR_NOT_FILE", kind.name)
}
