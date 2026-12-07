// SPDX-License-Identifier: Apache-2.0
package com.openbank.dispute.integration

import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE

@ApplicationScoped
class DisputeStartupProbe {
    @Suppress("UnusedParameter") // The event type binds the CDI startup observer.
    fun onStartup(@Observes event: StartupEvent) {
        val runtimeEvidence = System.getenv("OPENBANK_TEST_EVIDENCE_DIR") ?: return
        val directory = Path.of(runtimeEvidence)
        if (directory.fileName.toString() != "test") return
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("quarkus-startups.log"), "quarkus-startup\n", CREATE, APPEND)
    }
}
