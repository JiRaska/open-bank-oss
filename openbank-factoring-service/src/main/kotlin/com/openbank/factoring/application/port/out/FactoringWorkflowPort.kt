// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.port.out

/** Notifications are sent after the authoritative database command has committed. */
interface FactoringWorkflowPort {
    fun stateEntered(receivableId: String, state: String)
    fun accountingRequested(receivableId: String, operationId: String)
}
