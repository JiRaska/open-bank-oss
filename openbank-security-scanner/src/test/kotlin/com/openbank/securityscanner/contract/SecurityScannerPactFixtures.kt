// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import com.openbank.securityscanner.domain.IctIncident
import com.openbank.securityscanner.domain.IncidentCategory
import com.openbank.securityscanner.domain.IncidentSeverity
import com.openbank.securityscanner.domain.IncidentStatus
import com.openbank.securityscanner.domain.OwaspCategory
import com.openbank.securityscanner.domain.PlatformSecurityReport
import com.openbank.securityscanner.domain.SecurityFinding
import com.openbank.securityscanner.domain.ServiceScanResult
import com.openbank.securityscanner.domain.Severity
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.time.Instant
import java.util.UUID

/**
 * Shared fixtures for the Admin UI consumer pact and its provider replay.
 *
 * Both sides of the contract MUST see equivalent JSON: the Admin UI PactJS test drives the real
 * BFF handlers and declares these values, while the provider replay returns the same objects from
 * mocked services. [MAPPER] mirrors the Quarkus Jackson configuration for the supplementary JVM
 * fixtures (ISO-8601 instants, nulls included, declaration order).
 */
object SecurityScannerPactFixtures {

    // Jackson 3 writes java.time as ISO-8601 by default and sorts properties alphabetically by
    // default; declaration order is kept explicitly to match the fixtures.
    val MAPPER: ObjectMapper = jacksonMapperBuilder()
        .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .build()

    val GENERATED_AT: Instant = Instant.parse("2026-12-10T09:00:00Z")
    val SCANNED_AT: Instant = Instant.parse("2026-12-10T08:58:11Z")
    val INCIDENT_ID: UUID = UUID.fromString("2f6c9a1e-7b3d-4e5a-9c8f-1a2b3c4d5e6f")

    val REPORT = PlatformSecurityReport(
        reportId = "4c0ee5de-5c72-4f5f-a2fc-0fd6e367a513",
        generatedAt = GENERATED_AT,
        totalServices = 1,
        reachableServices = 1,
        serviceResults = listOf(
            ServiceScanResult(
                serviceName = "account-service",
                serviceUrl = "http://account-service.accounts.svc:8100",
                scannedAt = SCANNED_AT,
                durationMs = 1200,
                reachable = true,
                findings = listOf(
                    SecurityFinding(
                        id = "finding-pact-1",
                        category = OwaspCategory.A05_SECURITY_MISCONFIGURATION,
                        severity = Severity.MEDIUM,
                        title = "Content-Security-Policy header missing",
                        description = "The service does not send a Content-Security-Policy header.",
                        remediation = "Add a restrictive Content-Security-Policy header.",
                        cweId = "CWE-693",
                        cvssScore = 5.3,
                        endpoint = "/api/v1/accounts",
                        evidence = "header content-security-policy absent",
                    ),
                ),
                score = 87,
                grade = "B",
                tlsVersion = "TLSv1.3",
                headersPresent = linkedMapOf(
                    "strict-transport-security" to true,
                    "content-security-policy" to false,
                ),
                openApiAvailable = true,
                healthEndpointSecured = true,
            ),
        ),
        platformScore = 87,
        platformGrade = "B",
        criticalFindings = 0,
        highFindings = 0,
        owaspCoverage = linkedMapOf(
            *OwaspCategory.entries.map {
                it to if (it == OwaspCategory.A05_SECURITY_MISCONFIGURATION) 1 else 0
            }.toTypedArray(),
        ),
        complianceStatus = linkedMapOf("PSD2" to true, "EBA" to true, "GDPR" to true),
    )

    val INCIDENTS = listOf(
        IctIncident(
            id = INCIDENT_ID,
            title = "Kafka broker unreachable from payments namespace",
            description = "The payments-namespace services cannot reach the Kafka broker.",
            category = IncidentCategory.AVAILABILITY,
            severity = IncidentSeverity.P2_HIGH,
            status = IncidentStatus.OPEN,
            affectedServices = listOf("ledger", "transaction"),
            detectedAt = Instant.parse("2026-12-09T22:14:05Z"),
            reportedAt = Instant.parse("2026-12-09T22:15:31Z"),
            containedAt = null,
            resolvedAt = null,
            rtoMinutes = null,
            rpoMinutes = null,
            reportedToRegulator = false,
            regulatoryReportId = null,
            assignedTo = "soc-oncall",
            createdAt = Instant.parse("2026-12-09T22:15:31Z"),
            updatedAt = Instant.parse("2026-12-09T22:15:31Z"),
            aggregateRevision = 1,
        ),
    )

    fun reportJson(): String = MAPPER.writeValueAsString(REPORT)

    fun incidentsJson(): String = MAPPER.writeValueAsString(INCIDENTS)

    // Byte-exact serialization of SecurityScannerResource's 404 entity for "no scan completed
    // yet" — the consumer pact's negative case (ADR-0279) pins this literal body.
    const val NO_REPORT_JSON =
        """{"message":"No scan completed yet. POST /api/v1/security/scan to trigger."}"""
}
