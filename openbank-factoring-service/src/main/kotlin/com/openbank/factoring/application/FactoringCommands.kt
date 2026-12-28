// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import java.security.MessageDigest

@Suppress("TooGenericExceptionCaught", "SwallowedException") // Release the reservation, then propagate unchanged.
internal fun <T : Any> FactoringStore.command(
    key: String,
    fingerprint: String,
    kind: String,
    find: (String) -> T?,
    create: () -> Pair<String, T>,
): T {
    require(key.isNotBlank()) { "Idempotency key is required" }
    val reservation = beginCommand(key, fingerprint)
    val replayed = reservation.resultRef
    if (!reservation.acquired && replayed != null) {
        require(replayed.startsWith("$kind:")) { "Idempotency replay has an invalid target" }
        return find(replayed.substringAfter(':')) ?: throw FactoringNotFoundException("Replay target is missing")
    }
    check(reservation.acquired) { "An identical command is already in progress" }
    try {
        val (resultId, result) = create()
        completeCommand(key, fingerprint, "$kind:$resultId")
        return result
    } catch (e: RuntimeException) {
        abandonCommand(key, fingerprint)
        throw e
    }
}

internal fun hash(vararg values: Any): String {
    val canonical = values.joinToString("") { value -> value.toString().let { "${it.length}:$it" } }
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") {
        "%02x".format(it)
    }
}

internal fun exposure(receivables: List<Receivable>): Money = receivables.fold(Money.ZERO) { sum, item ->
    sum +
        (item.fundedAmount - minOf(item.collectedAmount, item.fundedAmount))
}
