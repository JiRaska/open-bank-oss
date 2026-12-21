// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.openbank.libs.persistence.outbox.PanacheOutboxEntityV2
import jakarta.persistence.Entity
import jakarta.persistence.Table

@Entity
@Table(name = "operational_resilience_outbox")
class ResilienceOutboxEntity : PanacheOutboxEntityV2()
