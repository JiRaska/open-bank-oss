// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.inventory

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.vulnintel.application.port.InventoryPort
import com.openbank.vulnintel.domain.InventoryEntry
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.domain.RelevanceRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jboss.logging.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream

/**
 * The running inventory: the findings file the `vuln-findings` CronJob publishes every 15 minutes
 * (ADR-0408 D3) — the same observation admin-ui counts from, so the agent and the badge cannot
 * disagree about what runs.
 *
 * Fails BLIND, never clean: a missing, oversized, malformed or stale file all answer
 * [InventorySnapshot.Unavailable]. A file that stopped refreshing says nothing about now.
 */
class FindingsFileInventoryAdapter(
    private val file: Path,
    private val maxAge: Duration,
    private val clock: Clock = Clock.systemUTC(),
) : InventoryPort {
    private val log = Logger.getLogger(FindingsFileInventoryAdapter::class.java)
    private val mapper = ObjectMapper()

    @Suppress("TooGenericExceptionCaught")
    override suspend fun snapshot(): InventorySnapshot = try {
        withContext(Dispatchers.IO) { parse(mapper.readTree(read(file))) }
    } catch (ex: Exception) {
        log.warnf("findings file unusable: %s", ex.javaClass.simpleName)
        InventorySnapshot.Unavailable("findings file unusable: ${ex.javaClass.simpleName}")
    }

    private fun read(path: Path): ByteArray {
        require(Files.size(path) <= MAX_PACKED_BYTES) { "findings file too large" }
        val bytes = GZIPInputStream(Files.newInputStream(path)).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES) { "findings file too large" }
        return bytes
    }

    private fun parse(doc: JsonNode): InventorySnapshot {
        require(doc.path("version").asInt() == 1) { "unknown findings version" }
        val age = Duration.between(Instant.parse(doc.required("generatedAt").asText()), clock.instant())
        if (age > maxAge || age < MAX_CLOCK_SKEW.negated()) {
            return InventorySnapshot.Unavailable("findings file is stale")
        }
        val critical = doc.required("rows").map(::criticalRow)
        val images = doc.required("images").map { image ->
            val name = image.required("image").required(REPOSITORY).asText()
            name to rowIndexes(image.required("findings")).mapNotNull { critical[it] }
        }
        val workloads = doc.required("workloads")
        val entries = workloads.flatMap { workload ->
            val (image, rows) = images[workload.required(WORKLOAD_IMAGE).asInt()]
            rows.map { it.copy(imageRepository = image, namespace = workload.required(0).asText()) }
        }
        return InventorySnapshot.Available(workloads.size(), entries.distinct())
    }

    /** Row indexes are stored as differences between neighbours. */
    private fun rowIndexes(steps: JsonNode): List<Int> =
        steps.map { it.asInt() }.runningReduce { index, step -> index + step }

    /**
     * Null when the row is not critical. A finding stored without a severity is placed by its CVSS
     * score, as everywhere else that reads this file (ADR-0408 D1).
     */
    private fun criticalRow(row: JsonNode): InventoryEntry? {
        val severity = row.required(ROW_SEVERITY).asText()
        val isCritical = severity == "Critical" ||
            (severity == "Unknown" && row.path(ROW_SCORE).asDouble(0.0) >= CRITICAL_SCORE)
        if (!isCritical) return null
        return InventoryEntry(
            vulnId = row.required(0).asText(),
            pkg = row.required(1).asText(),
            fixedVersion = row.path(ROW_FIXED).asText(""),
            severity = RelevanceRule.CRITICAL,
            imageRepository = "",
            namespace = "",
        )
    }

    private companion object {
        const val MAX_PACKED_BYTES = 10_000_000L
        const val MAX_BYTES = 50_000_000
        const val REPOSITORY = 1
        const val WORKLOAD_IMAGE = 3
        const val ROW_SEVERITY = 2
        const val ROW_SCORE = 3
        const val ROW_FIXED = 4
        const val CRITICAL_SCORE = 9.0
        val MAX_CLOCK_SKEW: Duration = Duration.ofMinutes(5)
    }
}
