// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.persistence

import org.flywaydb.core.api.callback.Callback
import org.flywaydb.core.api.callback.Context
import org.flywaydb.core.api.callback.Event

/** Bounds lock acquisition for migrations that take exclusive locks on live Transaction tables. */
class TransactionMigrationLockTimeoutCallback : Callback {
    // Flyway probes support with a null context while discovering callbacks.
    override fun supports(event: Event, context: Context?): Boolean = event == Event.BEFORE_EACH_MIGRATE

    override fun canHandleInTransaction(event: Event, context: Context?): Boolean = true

    override fun getCallbackName(): String = "transaction-migration-lock-timeout"

    override fun handle(event: Event, context: Context) {
        if (event != Event.BEFORE_EACH_MIGRATE) return
        val version = context.migrationInfo?.version?.version ?: return
        if (version !in LOCK_BOUNDED_VERSIONS) return
        context.connection.createStatement().use { it.execute("SET LOCAL lock_timeout = '5s'") }
    }

    private companion object {
        val LOCK_BOUNDED_VERSIONS = setOf("22", "29")
    }
}
