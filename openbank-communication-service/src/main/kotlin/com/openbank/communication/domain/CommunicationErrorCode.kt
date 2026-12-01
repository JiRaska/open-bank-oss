// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.communication.domain

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Communication failures exposed through the shared typed error model (ADR-0326). */
enum class CommunicationErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    COMMUNICATION_PERSONA_NOT_FOUND(ErrorCategory.NOT_FOUND, "The communication persona does not exist"),
    COMMUNICATION_STYLE_VERSION_NOT_FOUND(ErrorCategory.NOT_FOUND, "The style version does not exist"),
    COMMUNICATION_STYLE_VERSION_CONFLICT(ErrorCategory.CONFLICT, "The style version conflicts with its current state"),
    COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND(ErrorCategory.NOT_FOUND, "The playbook version does not exist"),
    COMMUNICATION_PLAYBOOK_VERSION_CONFLICT(
        ErrorCategory.CONFLICT,
        "The playbook version conflicts with its current state",
    ),
    COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND(ErrorCategory.NOT_FOUND, "The golden-set entry does not exist"),
    ;

    override val code: String get() = name
}
