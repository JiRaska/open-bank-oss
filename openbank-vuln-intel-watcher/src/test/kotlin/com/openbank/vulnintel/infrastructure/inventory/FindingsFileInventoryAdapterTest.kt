// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.inventory

import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.findingsFile
import com.openbank.vulnintel.gzip
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class FindingsFileInventoryAdapterTest {
    @TempDir
    lateinit var dir: Path
    private val now = Instant.parse("2026-12-24T06:00:00Z")

    private fun snapshot(bytes: ByteArray?): InventorySnapshot {
        val file = dir.resolve("vuln-findings.json.gz")
        bytes?.let { Files.write(file, it) }
        val adapter = FindingsFileInventoryAdapter(file, Duration.ofHours(3), Clock.fixed(now, ZoneOffset.UTC))
        return runBlocking { adapter.snapshot() }
    }

    @Test
    fun `index steps resolve to the right rows, per workload`() {
        val doc = """{"version":1,"generatedAt":"2026-12-24T05:50:00Z",
            "rows":[["CVE-2026-1","a","High",7.1,""],["CVE-2026-2","b","Critical",9.8,"2.0"],
                    ["CVE-2026-3","c","Unknown",9.1,""],["CVE-2026-4","d","Unknown",null,""]],
            "images":[{"image":["r","one","t",""],"findings":[1,1,1]},{"image":["r","two","t",""],"findings":[0]}],
            "workloads":[["ns-a","ReplicaSet","w",0,"app"],["ns-b","Pod","x",0,"app"],["ns-c","Pod","y",1,"app"]]}"""
        val result = snapshot(gzip(doc)) as InventorySnapshot.Available
        assertThat(result.totalReports).isEqualTo(3)
        assertThat(result.critical.map { listOf(it.vulnId, it.pkg, it.fixedVersion, it.imageRepository, it.namespace) })
            .containsExactlyInAnyOrder(
                listOf("CVE-2026-2", "b", "2.0", "one", "ns-a"),
                listOf("CVE-2026-3", "c", "", "one", "ns-a"),
                listOf("CVE-2026-2", "b", "2.0", "one", "ns-b"),
                listOf("CVE-2026-3", "c", "", "one", "ns-b"),
            )
    }

    @Test
    fun `a file that stopped refreshing is blind, one inside the bound is not`() {
        assertThat(snapshot(findingsFile(listOf("CVE-2026-1"), now.minus(Duration.ofMinutes(181)))))
            .isInstanceOf(InventorySnapshot.Unavailable::class.java)
        assertThat(snapshot(findingsFile(listOf("CVE-2026-1"), now.plus(Duration.ofHours(1)))))
            .isInstanceOf(InventorySnapshot.Unavailable::class.java)
        assertThat(snapshot(findingsFile(listOf("CVE-2026-1"), now.minus(Duration.ofMinutes(179)))))
            .isInstanceOf(InventorySnapshot.Available::class.java)
    }

    @Test
    fun `a missing, damaged or unknown file is blind, never an empty inventory`() {
        assertThat(snapshot(null)).isInstanceOf(InventorySnapshot.Unavailable::class.java)
        assertThat(snapshot("not gzip".toByteArray())).isInstanceOf(InventorySnapshot.Unavailable::class.java)
        assertThat(snapshot(gzip("{\"version\":2}"))).isInstanceOf(InventorySnapshot.Unavailable::class.java)
        assertThat(snapshot(gzip("{\"version\":1,\"generatedAt\":\"2026-12-24T05:50:00Z\"}")))
            .isInstanceOf(InventorySnapshot.Unavailable::class.java)
    }
}
